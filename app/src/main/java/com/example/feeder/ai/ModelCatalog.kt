package com.example.feeder.ai

/** What a model is used for. */
enum class ModelKind(val label: String) {
    TEXT_GENERATION("Text"),
    EMBEDDING("Embedding"),
}

/** Which chat template a model family speaks (3.1c multi-model). */
object ModelFamily {
    const val QWEN3 = "qwen3"
    const val LLAMA3 = "llama3"
    const val GEMMA4 = "gemma4"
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
    /** Chat template family; embeddings ignore it. */
    val family: String = ModelFamily.QWEN3,
    /** Context window the app requests when this model is active. */
    val contextTokens: Int = 4096,
    /** Worker threads the app requests when this model is active. */
    val threads: Int = 4,
    /** Embedding output dimension (0 for non-embedding models). */
    val dimension: Int = 0,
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
        description = "Ultra-low-end text model. Small and fast, but easily confused.",
        minRamMb = 2048,
        family = ModelFamily.QWEN3,
        contextTokens = 4096,
        threads = 4,
    )

    /**
     * The abliterated 0.6B query generator: same tiny footprint as the base
     * Qwen3 0.6B, but without the refusal direction so sensitive taste queries
     * are still invented instead of moralized. Used for discovery seeds
     * (RandomQueries) when installed; query batches stay well under 10 s.
     *
     * Publisher metadata verified from Hugging Face LFS (Dec 2026):
     * mradermacher/Qwen3-0.6B-abliterated-GGUF, static Q4_K_M.
     */
    val QWEN3_0_6B_ABLITERATED: ModelCatalogEntry = ModelCatalogEntry(
        id = "qwen3-0.6b-abliterated-q4-k-m",
        displayName = "Qwen3 0.6B Abliterated (Q4_K_M)",
        kind = ModelKind.TEXT_GENERATION,
        version = 1,
        fileName = "Qwen3-0.6B-abliterated.Q4_K_M.gguf",
        sizeBytes = 396_704_896L,
        sha256 = "405ecd904c83015cabaf2f30a8ecb52b5d71711752a78a363f7abad5fa1b5c97",
        url = "https://huggingface.co/mradermacher/Qwen3-0.6B-abliterated-GGUF/resolve/main/Qwen3-0.6B-abliterated.Q4_K_M.gguf",
        license = "Apache-2.0",
        description = "Fast abliterated 0.6B for discovery queries. Low heat, low RAM.",
        minRamMb = 2048,
        family = ModelFamily.QWEN3,
        contextTokens = 4096,
        threads = 4,
    )

    /**
     * Mid-tier abliterated cook candidate: Qwen3 1.7B abliterated Q4_K_M.
     * Roughly 1.1 GB (less than half of the 4B), so it stays responsive on CPU
     * mid-tier devices instead of dropping to ~1.5 tok/s on the 4B.
     *
     * Publisher metadata verified from Hugging Face LFS (Dec 2026):
     * mradermacher/Qwen3-1.7B-abliterated-GGUF, static Q4_K_M.
     */
    val QWEN3_1_7B_ABLITERATED: ModelCatalogEntry = ModelCatalogEntry(
        id = "qwen3-1.7b-abliterated-q4-k-m",
        displayName = "Qwen3 1.7B Abliterated (Q4_K_M)",
        kind = ModelKind.TEXT_GENERATION,
        version = 1,
        fileName = "Qwen3-1.7B-abliterated.Q4_K_M.gguf",
        sizeBytes = 1_107_409_024L,
        sha256 = "6fb5977ef935e2a54c0bd5ec45e841d5ba4256b2223c25b4f707553abac8f448",
        url = "https://huggingface.co/mradermacher/Qwen3-1.7B-abliterated-GGUF/resolve/main/Qwen3-1.7B-abliterated.Q4_K_M.gguf",
        license = "Apache-2.0",
        description = "Abliterated 1.7B cook model for mid-tier phones. Faster and cooler than 4B.",
        minRamMb = 6144,
        family = ModelFamily.QWEN3,
        contextTokens = 4096,
        threads = 4,
    )

    val LLAMA_3_2_1B: ModelCatalogEntry = ModelCatalogEntry(
        id = "llama-3.2-1b-q4-k-m",
        displayName = "Llama 3.2 1B (Q4_K_M)",
        kind = ModelKind.TEXT_GENERATION,
        version = 1,
        fileName = "Llama-3.2-1B-Instruct-Q4_K_M.gguf",
        sizeBytes = 807_694_464L,
        sha256 = "6f85a640a97cf2bf5b8e764087b1e83da0fdb51d7c9fab7d0fece9385611df83",
        url = "https://huggingface.co/bartowski/Llama-3.2-1B-Instruct-GGUF/resolve/main/Llama-3.2-1B-Instruct-Q4_K_M.gguf",
        license = "Llama 3.2 Community License",
        description = "Low-end text model for 6-8 GB phones.",
        minRamMb = 3072,
        family = ModelFamily.LLAMA3,
        contextTokens = 8192,
        threads = 4,
    )

    val GEMMA_4_E2B: ModelCatalogEntry = ModelCatalogEntry(
        id = "gemma-4-e2b-it-q4-k-m",
        displayName = "Gemma 4 E2B (Q4_K_M)",
        kind = ModelKind.TEXT_GENERATION,
        version = 1,
        fileName = "gemma-4-E2B-it-Q4_K_M.gguf",
        sizeBytes = 3_106_738_272L,
        sha256 = "740185b21d22ceb83a11c3aa62ad5842ef32c70f6096d756bbee85a1e4ec34b8",
        url = "https://huggingface.co/unsloth/gemma-4-E2B-it-GGUF/resolve/main/gemma-4-E2B-it-Q4_K_M.gguf",
        license = "Gemma Terms of Use",
        description = "Mid-tier text model for 8 GB phones.",
        minRamMb = 6144,
        family = ModelFamily.GEMMA4,
        contextTokens = 8192,
        threads = 4,
    )

    /**
     * The abliterated 4B main driver: Qwen3-4B-Instruct-2507 (non-thinking)
     * with the refusal direction removed, so a sensitive taste is summarized
     * instead of refused. Apache-2.0 base.
     */
    val QWEN3_4B_ABLITERATED: ModelCatalogEntry = ModelCatalogEntry(
        id = "qwen3-4b-instruct-2507-abliterated-q4-k-m",
        displayName = "Qwen3 4B Instruct 2507 Abliterated (Q4_K_M)",
        kind = ModelKind.TEXT_GENERATION,
        version = 1,
        fileName = "Qwen3-4B-Instruct-2507-abliterated.i1-Q4_K_M.gguf",
        sizeBytes = 2_497_280_416L,
        sha256 = "2ce8d9df06c01bdc6e17c5fa754bc31b6ee4fe9ea1634a8a20c3dfd84b18b317",
        url = "https://huggingface.co/mradermacher/Qwen3-4B-Instruct-2507-abliterated-i1-GGUF/resolve/main/Qwen3-4B-Instruct-2507-abliterated.i1-Q4_K_M.gguf",
        license = "Apache-2.0",
        description = "Abliterated non-thinking 4B. The main driver: fast on the NPU and " +
            "willing to describe any taste.",
        minRamMb = 6144,
        family = ModelFamily.QWEN3,
        // One Hexagon session cannot hold 8k of KV next to 2.5 GB of weights.
        contextTokens = 4096,
        threads = 4,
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
        dimension = 384,
    )

    /** Stable display order: text models smallest first, then embeddings. */
    val all: List<ModelCatalogEntry> = listOf(
        QWEN3_0_6B,
        QWEN3_0_6B_ABLITERATED,
        LLAMA_3_2_1B,
        QWEN3_1_7B_ABLITERATED,
        QWEN3_4B_ABLITERATED,
        GEMMA_4_E2B,
        MINILM,
    )

    fun find(id: String): ModelCatalogEntry? = all.firstOrNull { it.id == id }

    fun byKind(kind: ModelKind): List<ModelCatalogEntry> = all.filter { it.kind == kind }
}
