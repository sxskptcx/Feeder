package com.example.feeder.ai

/**
 * Phase 3.1c - which text model runs on this device.
 *
 * Pure JVM. The user's explicit choice wins when that model is installed;
 * otherwise the largest installed model that fits the device RAM is used.
 * Nothing is downloaded automatically: the Settings UI shows the recommendation.
 */
object ModelSelectionPolicy {

    data class Choice(
        /** Model id to run, or null when nothing usable is installed. */
        val activeId: String?,
        val selectedId: String,
        /** True when the explicit selection was unavailable and a fallback is used. */
        val fellBack: Boolean,
        val reason: String,
    )

    /** The model the app recommends for a device with [totalRamMb]. */
    fun recommendedId(totalRamMb: Int): String {
        val ram = totalRamMb.coerceAtLeast(0)
        return when {
            // The abliterated 4B is the main driver whenever it fits.
            ram >= ModelCatalog.QWEN3_4B_ABLITERATED.minRamMb ->
                ModelCatalog.QWEN3_4B_ABLITERATED.id
            ram >= ModelCatalog.LLAMA_3_2_1B.minRamMb -> ModelCatalog.LLAMA_3_2_1B.id
            else -> ModelCatalog.QWEN3_0_6B.id
        }
    }

    fun fits(entry: ModelCatalogEntry, totalRamMb: Int): Boolean =
        entry.minRamMb <= totalRamMb.coerceAtLeast(0)

    /**
     * Resolves the model to run. [installed] contains ids whose manifest row
     * and file are both present.
     */
    fun choose(
        selectedId: String,
        installed: Set<String>,
        totalRamMb: Int,
    ): Choice {
        val selected = selectedId.trim()
        if (selected.isNotEmpty() && selected in installed) {
            val entry = ModelCatalog.find(selected)
            if (entry != null && fits(entry, totalRamMb)) {
                return Choice(selected, selected, fellBack = false, reason = "Your choice")
            }
        }
        val candidates = ModelCatalog.byKind(ModelKind.TEXT_GENERATION)
            .filter { it.id in installed }
            .sortedByDescending { it.sizeBytes }
        // Prefer the model recommended for this device when installed; the
        // largest fitting one is only a fallback (size is a poor quality proxy).
        val recommended = recommendedId(totalRamMb)
        val fitting = candidates.firstOrNull { it.id == recommended && fits(it, totalRamMb) }
            ?: candidates.firstOrNull { fits(it, totalRamMb) }
        return when {
            fitting != null -> Choice(
                activeId = fitting.id,
                selectedId = selected,
                fellBack = selected.isNotEmpty() && selected != fitting.id,
                reason = if (selected.isNotEmpty() && selected != fitting.id) {
                    "Your selected model is not installed; using ${fitting.displayName}"
                } else {
                    "Best installed model for this device"
                },
            )
            candidates.isNotEmpty() -> Choice(
                activeId = null,
                selectedId = selected,
                fellBack = true,
                reason = "Installed models need more RAM than this device has",
            )
            else -> Choice(
                activeId = null,
                selectedId = selected,
                fellBack = false,
                reason = "No text model installed",
            )
        }
    }
}
