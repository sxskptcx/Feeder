package com.example.feeder.ai

/** What a model is used for. */
enum class ModelKind(val label: String) {
    TEXT_GENERATION("Text"),
    EMBEDDING("Embedding"),
}

/**
 * One model the app knows how to install (3.0a).
 *
 * The catalog is compiled into the app on purpose: [sha256] is the trust
 * anchor, so it must never come from the same place as the downloaded bytes.
 * A catalog entry is a *description*, not proof of installation - the
 * installed state lives in ai_models.json and the file on disk.
 */
data class ModelCatalogEntry(
    val id: String,
    val displayName: String,
    val kind: ModelKind,
    val version: Int,
    val fileName: String,
    val sizeBytes: Long,
    val sha256: String,
    val url: String,
    val license: String,
    val description: String = "",
    val minRamMb: Int = 0,
)

/**
 * The models Feeder can install.
 *
 * Checksums and sizes were read from the publishers' file metadata
 * (Hugging Face LFS object ids are SHA-256) in Dec 2026. A changed upstream
 * file must never be silently accepted: it will fail the checksum and the
 * version/conflict rules in [ModelStorePolicy] require an explicit decision.
 */
object ModelCatalog {

    val QWEN3_0_6B: ModelCatalogEntry = ModelCatalogEntry(
        id = "qwen3-0.6b-q4-k-m",
        displayName = "Qwen3 0.6B (Q4_K_M)",
        kind = ModelKind.TEXT_GENERATION,
        version = 1,
        fileName = "Qwen3-0.6B-Q4_K_M.gguf",
        sizeBytes = 396_705_472L,
        sha256 = "ac2d97712095a558e31573f62f466a3f9d93990898b0ec79d7c974c1780d524a",
        url = "https://huggingface.co/unsloth/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q4_K_M.gguf",
        license = "Apache-2.0",
        description = "On-device text model for menu updates and niche topic extraction.",
        minRamMb = 2048,
    )

    val MINILM: ModelCatalogEntry = ModelCatalogEntry(
        id = "all-minilm-l6-v2-int8",
        displayName = "all-MiniLM-L6-v2 (int8)",
        kind = ModelKind.EMBEDDING,
        version = 1,
        fileName = "all-MiniLM-L6-v2-qint8.onnx",
        sizeBytes = 23_026_053L,
        sha256 = "4278337fd0ff3c68bfb6291042cad8ab363e1d9fbc43dcb499fe91c871902474",
        url = "https://huggingface.co/sentence-transformers/all-MiniLM-L6-v2/resolve/main/onnx/model_qint8_arm64.onnx",
        license = "Apache-2.0",
        description = "384-dimension sentence embeddings for semantic ranking.",
        minRamMb = 1024,
    )

    /** Stable display order: text model first, then embeddings. */
    val all: List<ModelCatalogEntry> = listOf(QWEN3_0_6B, MINILM)

    fun find(id: String): ModelCatalogEntry? = all.firstOrNull { it.id == id }

    fun byKind(kind: ModelKind): List<ModelCatalogEntry> = all.filter { it.kind == kind }
}
