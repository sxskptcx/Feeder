package com.example.feeder.ai

/**
 * Phase 3.1c - which text model runs on this device and per task.
 *
 * Pure JVM. Two decisions live here:
 *  - the cook model the user chose (or the tier recommendation when nothing is
 *    chosen). RAM matters, but so does the SoC: a 4B model on a non-Hexagon CPU
 *    mid-tier phone runs at ~1.5 tok/s, so only Hexagon-capable devices
 *    recommend the 4B. Mid-tier CPU devices get the 1.7B candidate instead.
 *  - per-task routing: `RandomQueries` uses the light abliterated 0.6B whenever
 *    it is installed (fast, cool), while cook/polish use the selected cook
 *    model with a safe fallback.
 *
 * Nothing is downloaded automatically: the Settings UI shows the recommendation.
 */
object ModelSelectionPolicy {

    /** Biggest model bytes we consider viable on a CPU-only (no Hexagon) phone. */
    const val CPU_MAX_MODEL_BYTES: Long = 1_500_000_000L

    /** Query tasks: lightest usable installed model wins, abliterated preferred. */
    private val QUERY_MODEL_PREFERENCE: List<String> = listOf(
        ModelCatalog.QWEN3_0_6B_ABLITERATED.id,
        ModelCatalog.QWEN3_0_6B.id,
        ModelCatalog.LLAMA_3_2_1B.id,
        ModelCatalog.QWEN3_1_7B_ABLITERATED.id,
    )

    data class Choice(
        /** Model id to run, or null when nothing usable is installed. */
        val activeId: String?,
        val selectedId: String,
        /** True when the explicit selection was unavailable and a fallback is used. */
        val fellBack: Boolean,
        val reason: String,
    )

    private fun isQueryTask(task: AiTask?): Boolean =
        task == AiTask.RandomQueries

    /** The model the app recommends for [deviceBytes] (RAM + SoC tier). */
    fun recommendedId(totalRamMb: Int): String =
        recommendedId(DeviceBackendPolicy.Device(totalRamMb = totalRamMb))

    /** The model the app recommends for the device's RAM and SoC tier. */
    fun recommendedId(device: DeviceBackendPolicy.Device): String {
        val ram = device.totalRamMb.coerceAtLeast(0)
        val hexagon = DeviceBackendPolicy.hexagonCapable(device)
        return when {
            // The abliterated 4B is only recommended where it runs fast on the NPU.
            ram >= ModelCatalog.QWEN3_4B_ABLITERATED.minRamMb && hexagon ->
                ModelCatalog.QWEN3_4B_ABLITERATED.id
            // Mid-tier 6 GB+ CPU devices get the 1.7B instead of 4B (~1.5 tok/s).
            ram >= ModelCatalog.QWEN3_1_7B_ABLITERATED.minRamMb ->
                ModelCatalog.QWEN3_1_7B_ABLITERATED.id
            ram >= ModelCatalog.LLAMA_3_2_1B.minRamMb -> ModelCatalog.LLAMA_3_2_1B.id
            ram >= ModelCatalog.QWEN3_0_6B_ABLITERATED.minRamMb ->
                ModelCatalog.QWEN3_0_6B_ABLITERATED.id
            else -> ModelCatalog.QWEN3_0_6B.id
        }
    }

    fun fits(entry: ModelCatalogEntry, totalRamMb: Int): Boolean =
        entry.minRamMb <= totalRamMb.coerceAtLeast(0)

    /**
     * RAM fit plus the CPU tier ceiling: a 4B will not be auto-selected on a
     * non-Hexagon phone just because the RAM number is large enough.
     */
    fun usableOn(entry: ModelCatalogEntry, device: DeviceBackendPolicy.Device): Boolean {
        if (!fits(entry, device.totalRamMb)) return false
        if (DeviceBackendPolicy.hexagonCapable(device)) return true
        return entry.sizeBytes <= CPU_MAX_MODEL_BYTES
    }

    /**
     * Resolves the cook model to run. [installed] contains ids whose manifest
     * row and file are both present.
     */
    fun choose(
        selectedId: String,
        installed: Set<String>,
        totalRamMb: Int,
    ): Choice = choose(
        selectedId,
        installed,
        DeviceBackendPolicy.Device(totalRamMb = totalRamMb),
    )

    fun choose(
        selectedId: String,
        installed: Set<String>,
        device: DeviceBackendPolicy.Device,
    ): Choice {
        val selected = selectedId.trim()
        val selectedEntry = selected.takeIf { it.isNotEmpty() }?.let(ModelCatalog::find)
        if (selectedEntry != null && selected in installed && fits(selectedEntry, device.totalRamMb)) {
            val slowOnCpu = !DeviceBackendPolicy.hexagonCapable(device) &&
                selectedEntry.sizeBytes > CPU_MAX_MODEL_BYTES
            return Choice(
                activeId = selected,
                selectedId = selected,
                fellBack = false,
                reason = if (slowOnCpu) "Your choice (heavy for CPU-only)" else "Your choice",
            )
        }
        val allInstalled = ModelCatalog.byKind(ModelKind.TEXT_GENERATION)
            .filter { it.id in installed }
        val candidates = allInstalled.filter { fits(it, device.totalRamMb) }
        val usable = candidates
            .filter { usableOn(it, device) }
            .sortedByDescending { it.sizeBytes }
        val recommended = recommendedId(device)
        val fitting = usable.firstOrNull { it.id == recommended }
            ?: usable.firstOrNull()
        if (fitting != null) {
            val fellBack = selected.isNotEmpty() && selected != fitting.id
            return Choice(
                activeId = fitting.id,
                selectedId = selected,
                fellBack = fellBack,
                reason = when {
                    fellBack -> "Your selected model is not installed; using ${fitting.displayName}"
                    fitting.id == recommended -> "Best model for this device"
                    else -> "Best usable installed model for this device"
                },
            )
        }
        // Last resort: an explicit-only heavy model on a CPU device still runs
        // rather than leaving the user with no text model at all.
        val heavy = candidates.sortedByDescending { it.sizeBytes }.firstOrNull()
        if (heavy != null) {
            return Choice(
                activeId = heavy.id,
                selectedId = selected,
                fellBack = selected.isNotEmpty() && selected != heavy.id,
                reason = "Only ${heavy.displayName} is installed; expect slow CPU generation",
            )
        }
        return when {
            allInstalled.isNotEmpty() -> Choice(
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

    /**
     * Per-task route: queries prefer the light abliterated 0.6B; cook and
     * polish use the selected cook model with the normal fallback chain.
     */
    fun route(
        task: AiTask?,
        selectedId: String,
        installed: Set<String>,
        device: DeviceBackendPolicy.Device,
    ): Choice {
        if (!isQueryTask(task)) return choose(selectedId, installed, device)
        val light = QUERY_MODEL_PREFERENCE.asSequence()
            .mapNotNull(ModelCatalog::find)
            .firstOrNull { it.id in installed && fits(it, device.totalRamMb) }
        if (light != null) {
            return Choice(
                activeId = light.id,
                selectedId = selectedId.trim(),
                fellBack = false,
                reason = "Discovery queries use ${light.displayName}",
            )
        }
        val fallback = choose(selectedId, installed, device)
        return if (fallback.activeId == null) fallback else fallback.copy(
            reason = "Queries fall back to ${fallback.reason}",
        )
    }

    fun route(
        task: AiTask?,
        selectedId: String,
        installed: Set<String>,
        totalRamMb: Int,
    ): Choice = route(
        task,
        selectedId,
        installed,
        DeviceBackendPolicy.Device(totalRamMb = totalRamMb),
    )
}
