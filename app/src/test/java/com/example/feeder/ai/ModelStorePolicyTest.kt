package com.example.feeder.ai

import com.example.feeder.storage.StorageFiles
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Edge-case rules of the model store: checksum/file-name validation, the
 * version and downgrade matrix, and defensive manifest handling.
 */
class ModelStorePolicyTest {

    private val shaA = "a".repeat(64)
    private val shaB = "b".repeat(64)

    private fun entry(
        id: String = "test-model",
        version: Int = 1,
        fileName: String = "model.bin",
        size: Long = 1_000,
        sha: String = shaA,
        url: String = "https://example.com/model.bin",
        displayName: String = "Test model",
    ) = ModelCatalogEntry(
        id = id,
        displayName = displayName,
        kind = ModelKind.TEXT_GENERATION,
        version = version,
        fileName = fileName,
        sizeBytes = size,
        sha256 = sha,
        url = url,
        license = "MIT",
    )

    private fun installed(
        id: String = "test-model",
        version: Int = 1,
        fileName: String = "$id.bin",
        size: Long = 1_000,
        sha: String = shaA,
        at: Long = 1,
    ) = InstalledModel(
        id = id,
        version = version,
        fileName = fileName,
        sizeBytes = size,
        sha256 = sha,
        installedAt = at,
    )

    // ------------------------------------------------------------------
    // Checksum / file name / catalog validation
    // ------------------------------------------------------------------

    @Test
    fun `normalizeSha256 accepts upper case and rejects hostile values`() {
        assertEquals(shaA, ModelStorePolicy.normalizeSha256(shaA.uppercase()))
        assertEquals(shaA, ModelStorePolicy.normalizeSha256("  $shaA  "))
        assertNull(ModelStorePolicy.normalizeSha256(""))
        assertNull(ModelStorePolicy.normalizeSha256("abc"))
        assertNull(ModelStorePolicy.normalizeSha256("a".repeat(63)))
        assertNull(ModelStorePolicy.normalizeSha256("a".repeat(65)))
        assertNull(ModelStorePolicy.normalizeSha256("g".repeat(64)))
        assertNull(ModelStorePolicy.normalizeSha256("é".repeat(64)))
        assertNull(ModelStorePolicy.normalizeSha256("a".repeat(63) + "\u0000"))
    }

    @Test
    fun `safeFileName rejects traversal separators and temp suffixes`() {
        assertEquals("model.gguf", ModelStorePolicy.safeFileName("model.gguf"))
        assertEquals("a", ModelStorePolicy.safeFileName("a"))
        assertEquals(
            "Qwen3-0.6B-Q4_K_M.gguf",
            ModelStorePolicy.safeFileName("Qwen3-0.6B-Q4_K_M.gguf"),
        )
        for (bad in listOf(
            "", "   ", ".", "..", "../model.bin", "dir/model.bin", "dir\\model.bin",
            ".hidden", "model.bin.part", "model.bin.tmp", "mo del.bin", "m\u0000odel.bin",
            "x".repeat(97),
        )) {
            assertNull("expected '$bad' to be rejected", ModelStorePolicy.safeFileName(bad))
        }
    }

    @Test
    fun `validate rejects every malformed catalog field`() {
        assertNull(ModelStorePolicy.validate(entry()))
        assertNotNull(ModelStorePolicy.validate(entry(id = "UPPER")))
        assertNotNull(ModelStorePolicy.validate(entry(id = "")))
        assertNotNull(ModelStorePolicy.validate(entry(displayName = "  ")))
        assertNotNull(ModelStorePolicy.validate(entry(fileName = "../escape")))
        assertNotNull(ModelStorePolicy.validate(entry(version = 0)))
        assertNotNull(ModelStorePolicy.validate(entry(version = -4)))
        assertNotNull(ModelStorePolicy.validate(entry(size = 0)))
        assertNotNull(ModelStorePolicy.validate(entry(size = -1)))
        assertNotNull(ModelStorePolicy.validate(entry(size = ModelStorePolicy.MAX_MODEL_BYTES + 1)))
        assertNotNull(ModelStorePolicy.validate(entry(sha = "not-a-checksum")))
        assertNotNull(ModelStorePolicy.validate(entry(url = "http://example.com/model.bin")))
        assertNotNull(ModelStorePolicy.validate(entry(url = "file:///tmp/model.bin")))
        assertNotNull(ModelStorePolicy.validate(entry(url = "https:///model.bin")))
        assertNotNull(ModelStorePolicy.validate(entry(url = "https://example.com/" + "x".repeat(600))))
    }

    // ------------------------------------------------------------------
    // Version / downgrade rules
    // ------------------------------------------------------------------

    @Test
    fun `plan installs when nothing is installed`() {
        val plan = ModelStorePolicy.plan(entry(), installed = null, filePresent = false)
        assertEquals(InstallAction.INSTALL, plan.action)
        assertFalse(plan.requiresConfirmation)
        assertTrue(plan.canDownload)
    }

    @Test
    fun `plan upgrades an older installed version`() {
        val plan = ModelStorePolicy.plan(
            entry(version = 2, sha = shaB),
            installed(version = 1),
            filePresent = true,
        )
        assertEquals(InstallAction.UPGRADE, plan.action)
        assertFalse(plan.requiresConfirmation)
        assertTrue(plan.canDownload)
    }

    @Test
    fun `plan reports up to date and repair`() {
        val upToDate = ModelStorePolicy.plan(entry(), installed(), filePresent = true)
        assertEquals(InstallAction.UP_TO_DATE, upToDate.action)
        assertFalse(upToDate.canDownload)

        val repair = ModelStorePolicy.plan(entry(), installed(), filePresent = false)
        assertEquals(InstallAction.REPAIR, repair.action)
        assertTrue(repair.canDownload)
    }

    @Test
    fun `plan asks before replacing a changed same-version file`() {
        val conflict = ModelStorePolicy.plan(
            entry(sha = shaB),
            installed(sha = shaA),
            filePresent = true,
        )
        assertEquals(InstallAction.CONFLICT, conflict.action)
        assertTrue(conflict.requiresConfirmation)
        assertFalse(conflict.canDownload)

        val forced = ModelStorePolicy.plan(
            entry(sha = shaB),
            installed(sha = shaA),
            filePresent = true,
            force = true,
        )
        assertEquals(InstallAction.REINSTALL, forced.action)
        assertFalse(forced.requiresConfirmation)
        assertTrue(forced.canDownload)
    }

    @Test
    fun `plan blocks downgrades unless explicitly allowed`() {
        val blocked = ModelStorePolicy.plan(
            entry(version = 1),
            installed(version = 3),
            filePresent = true,
        )
        assertEquals(InstallAction.BLOCKED, blocked.action)
        assertTrue(blocked.requiresConfirmation)
        assertFalse(blocked.canDownload)

        val allowed = ModelStorePolicy.plan(
            entry(version = 1),
            installed(version = 3),
            filePresent = true,
            allowDowngrade = true,
        )
        assertEquals(InstallAction.DOWNGRADE, allowed.action)
        assertFalse(allowed.requiresConfirmation)
        assertTrue(allowed.canDownload)

        // A missing file never turns a downgrade into an automatic install.
        val missing = ModelStorePolicy.plan(
            entry(version = 1),
            installed(version = 3),
            filePresent = false,
        )
        assertEquals(InstallAction.BLOCKED, missing.action)
    }

    @Test
    fun `plan rejects invalid catalog entries`() {
        val plan = ModelStorePolicy.plan(entry(sha = "bad"), installed = null, filePresent = false)
        assertEquals(InstallAction.INVALID, plan.action)
        assertFalse(plan.canDownload)
    }

    @Test
    fun `status maps every state`() {
        assertEquals(
            ModelStatus.NOT_INSTALLED,
            ModelStorePolicy.status(entry(), null, false),
        )
        assertEquals(
            ModelStatus.INSTALLED,
            ModelStorePolicy.status(entry(), installed(), true),
        )
        assertEquals(
            ModelStatus.MISSING,
            ModelStorePolicy.status(entry(), installed(), false),
        )
        assertEquals(
            ModelStatus.UPDATE_AVAILABLE,
            ModelStorePolicy.status(entry(version = 2), installed(version = 1), true),
        )
        assertEquals(
            ModelStatus.NEWER_INSTALLED,
            ModelStorePolicy.status(entry(version = 1), installed(version = 2), true),
        )
        assertEquals(
            ModelStatus.CONFLICT,
            ModelStorePolicy.status(entry(sha = shaB), installed(sha = shaA), true),
        )
        assertEquals(
            ModelStatus.INVALID,
            ModelStorePolicy.status(entry(id = "BAD ID"), null, false),
        )
    }

    // ------------------------------------------------------------------
    // Manifest sanitizing / editing
    // ------------------------------------------------------------------

    @Test
    fun `sanitizeManifest drops hostile rows and keeps the newest duplicate`() {
        val stored = StoredAiModels(
            models = listOf(
                installed(id = "ok", at = 5),
                installed(id = "dup", version = 1, at = 10),
                installed(id = "dup", version = 2, at = 1),
                installed(id = "dup", version = 2, at = 9),
                installed(id = "bad-sha").copy(sha256 = "zzz"),
                installed(id = "bad-name").copy(fileName = "../escape.bin"),
                installed(id = "bad-size").copy(sizeBytes = -5),
                installed(id = "zero-version").copy(version = 0),
                installed(id = "BAD ID"),
            ),
        )
        val clean = ModelStorePolicy.sanitizeManifest(stored)
        assertEquals(listOf("dup", "ok"), clean.models.map { it.id })
        assertEquals(2, clean.models.first { it.id == "dup" }.version)
        assertEquals(9, clean.models.first { it.id == "dup" }.installedAt)
        assertEquals(ModelStorePolicy.FORMAT, clean.format)
        assertEquals(ModelStorePolicy.VERSION, clean.version)
    }

    @Test
    fun `sanitizeManifest caps the list and sorts newest first`() {
        val rows = (1..(ModelStorePolicy.MAX_MODELS + 5)).map {
            installed(id = "m$it", at = it.toLong())
        }
        val clean = ModelStorePolicy.sanitizeManifest(StoredAiModels(models = rows))
        assertEquals(ModelStorePolicy.MAX_MODELS, clean.models.size)
        assertEquals("m21", clean.models.first().id)
        assertEquals("m6", clean.models.last().id)
        assertEquals(
            emptyList<InstalledModel>(),
            ModelStorePolicy.sanitizeManifest(StoredAiModels(models = rows), maxModels = 0).models,
        )
    }

    @Test
    fun `sanitize repairs bounds and strips control characters`() {
        val dirty = InstalledModel(
            id = "model",
            version = 1,
            fileName = "file.bin",
            sizeBytes = 10,
            sha256 = shaA.uppercase(),
            installedAt = -50,
            sourceUrl = "https://example.com/\u0000model" + "x".repeat(600),
            license = "\u0001MIT" + "y".repeat(100),
        )
        val clean = ModelStorePolicy.sanitize(dirty)!!
        assertEquals(0, clean.installedAt)
        assertEquals(shaA, clean.sha256)
        assertFalse(clean.sourceUrl.contains("\u0000"))
        assertTrue(clean.sourceUrl.length <= 512)
        assertTrue(clean.license.length <= 48)
        assertNull(ModelStorePolicy.sanitize(dirty.copy(fileName = "..")))
    }

    @Test
    fun `upsert replaces by id and keeps the list capped`() {
        var models = emptyList<InstalledModel>()
        for (index in 1..(ModelStorePolicy.MAX_MODELS + 3)) {
            models = ModelStorePolicy.upsert(
                models,
                installed(id = "m$index", at = index.toLong()),
            )
        }
        assertEquals(ModelStorePolicy.MAX_MODELS, models.size)
        assertEquals("m19", models.first().id)

        val replaced = ModelStorePolicy.upsert(models, installed(id = "m19", version = 4, at = 99))
        assertEquals(ModelStorePolicy.MAX_MODELS, replaced.size)
        assertEquals(1, replaced.count { it.id == "m19" })
        assertEquals(4, replaced.first { it.id == "m19" }.version)
        assertEquals("m19", replaced.first().id)

        // An invalid row changes nothing.
        assertEquals(models, ModelStorePolicy.upsert(models, installed(id = "x").copy(sha256 = "")))
    }

    @Test
    fun `remove deletes only the matching id`() {
        val models = listOf(installed(id = "a"), installed(id = "b"))
        assertEquals(listOf("b"), ModelStorePolicy.remove(models, "a").map { it.id })
        assertEquals(models, ModelStorePolicy.remove(models, "missing"))
    }

    @Test
    fun `manifest never lets two ids share one file`() {
        val shared = listOf(
            installed(id = "old", fileName = "same.bin", at = 1),
            installed(id = "new", fileName = "same.bin", at = 9),
        )
        val clean = ModelStorePolicy.sanitizeManifest(StoredAiModels(models = shared))
        assertEquals(listOf("new"), clean.models.map { it.id })

        val upserted = ModelStorePolicy.upsert(
            listOf(installed(id = "old", fileName = "same.bin")),
            installed(id = "new", fileName = "same.bin"),
        )
        assertEquals(listOf("new"), upserted.map { it.id })
    }

    @Test
    fun `bundled catalog entries are valid and unique`() {
        val entries = ModelCatalog.all
        assertTrue(entries.isNotEmpty())
        assertEquals(entries.size, entries.map { it.id }.toSet().size)
        assertEquals(entries.size, entries.map { it.fileName }.toSet().size)
        for (entry in entries) {
            assertNull("${entry.id}: ${ModelStorePolicy.validate(entry)}", ModelStorePolicy.validate(entry))
            assertTrue(entry.sizeBytes > 0)
        }
        assertEquals(ModelCatalog.QWEN3_0_6B, ModelCatalog.find(ModelCatalog.QWEN3_0_6B.id))
        assertNull(ModelCatalog.find("does-not-exist"))
        assertEquals(
            listOf(ModelCatalog.MINILM),
            ModelCatalog.byKind(ModelKind.EMBEDDING),
        )
    }

    @Test
    fun `manifest JSON round trips and is registered as a data file`() {
        val manifest = StoredAiModels(models = listOf(installed()))
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val decoded = json.decodeFromString<StoredAiModels>(json.encodeToString(manifest))
        assertEquals(manifest, decoded)
        assertTrue(StorageFiles.AI_MODELS in StorageFiles.all)
        assertTrue(StorageFiles.isDataFile(StorageFiles.AI_MODELS))
        // Unknown future fields are ignored instead of failing the read.
        assertNotNull(
            json.decodeFromString<StoredAiModels>(
                """{"format":"feeder-ai-models","version":1,"models":[],"future":true}""",
            ),
        )
    }

    @Test
    fun `installedBytes and formatBytes handle boundaries`() {
        assertEquals(0, ModelStorePolicy.installedBytes(emptyList()))
        assertEquals(
            3_000,
            ModelStorePolicy.installedBytes(
                listOf(installed(size = 1_000), installed(id = "b", size = 2_000)),
            ),
        )
        assertEquals("0 B", ModelStorePolicy.formatBytes(0))
        assertEquals("999 B", ModelStorePolicy.formatBytes(999))
        assertEquals("1.0 KB", ModelStorePolicy.formatBytes(1_000))
        assertEquals("1.5 MB", ModelStorePolicy.formatBytes(1_500_000))
        assertEquals("2.0 GB", ModelStorePolicy.formatBytes(2_000_000_000))
        assertEquals("0 B", ModelStorePolicy.formatBytes(-10))
        assertTrue(ModelStorePolicy.formatBytes(Long.MAX_VALUE).endsWith("GB"))
    }
}
