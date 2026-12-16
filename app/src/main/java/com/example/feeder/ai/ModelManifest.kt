package com.example.feeder.ai

import kotlinx.serialization.Serializable
import java.util.Locale

/**
 * The installed-model manifest (3.0a), persisted as ai_models.json.
 *
 * It records WHAT was installed and the checksum it had - never the bytes.
 * Model files live in the app-private models/ directory and are deliberately
 * outside the Feeder document store: they are large, re-downloadable, and not
 * part of the user's data backup. After a restore the manifest may name a file
 * that no longer exists; the UI reports it as missing and offers a re-download.
 */
@Serializable
data class StoredAiModels(
    val format: String = ModelStorePolicy.FORMAT,
    val version: Int = ModelStorePolicy.VERSION,
    val models: List<InstalledModel> = emptyList(),
)

/** One successfully verified model file. */
@Serializable
data class InstalledModel(
    val id: String,
    val version: Int = 1,
    val fileName: String = "",
    val sizeBytes: Long = 0,
    val sha256: String = "",
    val installedAt: Long = 0,
    val sourceUrl: String = "",
    val license: String = "",
)

/** What the UI shows for one catalog/orphan row. */
enum class ModelStatus {
    INVALID,
    NOT_INSTALLED,
    INSTALLED,
    MISSING,
    UPDATE_AVAILABLE,
    NEWER_INSTALLED,
    CONFLICT,
    ORPHAN,
}

/** What installing a catalog entry would do right now. */
enum class InstallAction {
    INSTALL,
    UPGRADE,
    DOWNGRADE,
    REPAIR,
    REINSTALL,
    UP_TO_DATE,
    CONFLICT,
    BLOCKED,
    INVALID,
}

data class InstallPlan(
    val action: InstallAction,
    val requiresConfirmation: Boolean,
    val reason: String,
) {
    val canDownload: Boolean
        get() = action == InstallAction.INSTALL ||
            action == InstallAction.UPGRADE ||
            action == InstallAction.DOWNGRADE ||
            action == InstallAction.REPAIR ||
            action == InstallAction.REINSTALL
}

/**
 * Pure rules for the model store: what a manifest row may contain, which
 * version wins, and when a download needs an explicit confirmation.
 *
 * Deliberately Android-free so every hostile-input and version case runs as a
 * JVM unit test (ModelStorePolicyTest).
 */
object ModelStorePolicy {

    const val FORMAT: String = "feeder-ai-models"
    const val VERSION: Int = 1

    /** Bounded so a hostile/hand-edited manifest cannot grow forever. */
    const val MAX_MODELS: Int = 16

    /** Hard ceiling for one model file (4 GiB). */
    const val MAX_MODEL_BYTES: Long = 16L * 1024 * 1024 * 1024

    private const val MAX_ID_CHARS = 64
    private const val MAX_FILE_NAME_CHARS = 96
    private const val MAX_URL_CHARS = 512
    private const val MAX_LICENSE_CHARS = 48

    private val ID_PATTERN = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")
    private val FILE_NAME_PATTERN = Regex("^[A-Za-z0-9_][A-Za-z0-9._-]{0,95}$")
    private val SHA256_PATTERN = Regex("^[0-9a-f]{64}$")

    /** Lower-case 64-hex checksum, or null when [value] is not a SHA-256. */
    fun normalizeSha256(value: String): String? {
        val clean = value.trim().lowercase(Locale.US)
        return clean.takeIf { SHA256_PATTERN.matches(it) }
    }

    /**
     * A file name that can never escape the models directory: no path
     * separators, no "." / "..", no leading dot and no reserved temp suffix.
     */
    fun safeFileName(value: String): String? {
        val name = value.trim()
        if (name.isEmpty() || name.length > MAX_FILE_NAME_CHARS) return null
        if (name == "." || name == "..") return null
        if (name.endsWith(".part") || name.endsWith(".tmp")) return null
        if (!FILE_NAME_PATTERN.matches(name)) return null
        return name
    }

    fun safeId(value: String): String? {
        val id = value.trim()
        return id.takeIf { ID_PATTERN.matches(it) }
    }

    /** Null when the catalog entry is usable, otherwise a human reason. */
    fun validate(entry: ModelCatalogEntry): String? {
        if (safeId(entry.id) == null) return "Invalid model id"
        if (entry.displayName.isBlank()) return "Missing model name"
        if (safeFileName(entry.fileName) == null) return "Invalid file name"
        if (entry.version < 1) return "Invalid model version"
        if (entry.sizeBytes <= 0 || entry.sizeBytes > MAX_MODEL_BYTES) return "Invalid model size"
        if (normalizeSha256(entry.sha256) == null) return "Invalid model checksum"
        if (entry.url.length > MAX_URL_CHARS) return "Model URL is too long"
        if (!entry.url.startsWith("https://")) return "Model URL must use HTTPS"
        if (entry.url.removePrefix("https://").substringBefore('/').isBlank()) {
            return "Model URL has no host"
        }
        return null
    }

    /**
     * Version/downgrade rules for one catalog entry against the manifest:
     *  - nothing installed            -> INSTALL
     *  - newer catalog version        -> UPGRADE
     *  - same version, same checksum  -> UP_TO_DATE (or REPAIR if the file is gone)
     *  - same version, other checksum -> CONFLICT unless [force]
     *  - older catalog version        -> BLOCKED unless [allowDowngrade]
     */
    fun plan(
        entry: ModelCatalogEntry,
        installed: InstalledModel?,
        filePresent: Boolean,
        allowDowngrade: Boolean = false,
        force: Boolean = false,
    ): InstallPlan {
        val invalid = validate(entry)
        if (invalid != null) return InstallPlan(InstallAction.INVALID, false, invalid)
        if (installed == null) {
            return InstallPlan(InstallAction.INSTALL, false, "Not installed")
        }

        val comparison = entry.version.compareTo(installed.version)
        if (comparison < 0) {
            return if (allowDowngrade) {
                InstallPlan(
                    InstallAction.DOWNGRADE,
                    false,
                    "Downgrade from v${installed.version} to v${entry.version}",
                )
            } else {
                InstallPlan(
                    InstallAction.BLOCKED,
                    true,
                    "v${installed.version} is installed; the catalog offers v${entry.version}",
                )
            }
        }
        if (comparison > 0) {
            return InstallPlan(
                InstallAction.UPGRADE,
                false,
                "Update v${installed.version} → v${entry.version}",
            )
        }

        val sameContent = entry.sha256.equals(installed.sha256, ignoreCase = true) &&
            entry.sizeBytes == installed.sizeBytes
        if (sameContent) {
            return if (filePresent) {
                InstallPlan(InstallAction.UP_TO_DATE, false, "Installed and verified")
            } else {
                InstallPlan(InstallAction.REPAIR, false, "The file is missing; download it again")
            }
        }
        return if (force) {
            InstallPlan(
                InstallAction.REINSTALL,
                false,
                "Replacing the changed file for v${entry.version}",
            )
        } else {
            InstallPlan(
                InstallAction.CONFLICT,
                true,
                "The catalog file for v${entry.version} changed (different checksum)",
            )
        }
    }

    fun status(
        entry: ModelCatalogEntry,
        installed: InstalledModel?,
        filePresent: Boolean,
    ): ModelStatus {
        if (validate(entry) != null) return ModelStatus.INVALID
        if (installed == null) return ModelStatus.NOT_INSTALLED
        if (entry.version > installed.version) return ModelStatus.UPDATE_AVAILABLE
        if (entry.version < installed.version) return ModelStatus.NEWER_INSTALLED
        val sameContent = entry.sha256.equals(installed.sha256, ignoreCase = true) &&
            entry.sizeBytes == installed.sizeBytes
        if (!sameContent) return ModelStatus.CONFLICT
        return if (filePresent) ModelStatus.INSTALLED else ModelStatus.MISSING
    }

    /** Repairs and bounds one persisted manifest row; null when unusable. */
    fun sanitize(model: InstalledModel): InstalledModel? {
        val id = safeId(model.id) ?: return null
        val fileName = safeFileName(model.fileName) ?: return null
        val sha = normalizeSha256(model.sha256) ?: return null
        if (model.version < 1) return null
        if (model.sizeBytes <= 0 || model.sizeBytes > MAX_MODEL_BYTES) return null
        return InstalledModel(
            id = id,
            version = model.version,
            fileName = fileName,
            sizeBytes = model.sizeBytes,
            sha256 = sha,
            installedAt = model.installedAt.coerceAtLeast(0),
            sourceUrl = clean(model.sourceUrl, MAX_URL_CHARS),
            license = clean(model.license, MAX_LICENSE_CHARS),
        )
    }

    /**
     * Reads any persisted manifest defensively: invalid rows are dropped,
     * duplicate ids keep the newest (version, then installedAt), and the list
     * is capped and sorted newest-first for deterministic output.
     */
    fun sanitizeManifest(
        stored: StoredAiModels,
        maxModels: Int = MAX_MODELS,
    ): StoredAiModels {
        val keep = maxModels.coerceAtLeast(0)
        val byId = LinkedHashMap<String, InstalledModel>()
        for (row in stored.models) {
            val clean = sanitize(row) ?: continue
            val existing = byId[clean.id]
            if (existing == null || isNewer(clean, existing)) byId[clean.id] = clean
        }
        val models = byId.values
            .sortedWith(compareByDescending<InstalledModel> { it.installedAt }.thenBy { it.id })
            // Two ids must never share one file: deleting one would break the other.
            .distinctBy { it.fileName }
            .take(keep)
        return StoredAiModels(
            format = FORMAT,
            version = VERSION,
            models = models,
        )
    }

    private fun isNewer(a: InstalledModel, b: InstalledModel): Boolean =
        a.version > b.version || (a.version == b.version && a.installedAt > b.installedAt)

    fun find(models: List<InstalledModel>, id: String): InstalledModel? =
        models.firstOrNull { it.id == id }

    /** Inserts [model] as the newest row, replacing any row with the same id or file. */
    fun upsert(
        models: List<InstalledModel>,
        model: InstalledModel,
        maxModels: Int = MAX_MODELS,
    ): List<InstalledModel> {
        val clean = sanitize(model) ?: return models.take(maxModels.coerceAtLeast(0))
        val remaining = models.filterNot { it.id == clean.id || it.fileName == clean.fileName }
        return (listOf(clean) + remaining).take(maxModels.coerceAtLeast(0))
    }

    fun remove(models: List<InstalledModel>, id: String): List<InstalledModel> =
        models.filterNot { it.id == id }

    fun installedBytes(models: List<InstalledModel>): Long =
        models.sumOf { it.sizeBytes.coerceAtLeast(0) }

    fun formatBytes(bytes: Long): String {
        val value = bytes.coerceAtLeast(0)
        return when {
            value >= 1_000_000_000L -> String.format(Locale.US, "%.1f GB", value / 1_000_000_000.0)
            value >= 1_000_000L -> String.format(Locale.US, "%.1f MB", value / 1_000_000.0)
            value >= 1_000L -> String.format(Locale.US, "%.1f KB", value / 1_000.0)
            else -> "$value B"
        }
    }

    private fun clean(value: String, maxChars: Int): String =
        value.filter { it.code >= 0x20 && it.code != 0x7F }
            .trim()
            .take(maxChars)
}
