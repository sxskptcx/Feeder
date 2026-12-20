package com.example.feeder.ai

/**
 * Phase 3.1c - chooses the llama.cpp backend for this device.
 *
 * Pure JVM so every branch is testable with real device dumps:
 *  - Hexagon NPU on Qualcomm phones: one virtual session for models up to
 *    ~2 GB, two sessions above that (each session has ~3.5 GB of address
 *    space; the 8B does not fit one).
 *  - CPU everywhere else, and on anything that cannot hold the model.
 *  - GPU (Adreno OpenCL) is kept as a named option but is not chosen yet:
 *    the device spike showed working prefill but the decode process was
 *    killed, so it is not "rock solid".
 */
object DeviceBackendPolicy {

    const val CPU: String = "cpu"
    const val GPU: String = "gpu"
    const val HTP1: String = "htp1"
    const val HTP2: String = "htp2"

    /** Weights above this are not attempted on one Hexagon session (~3.5 GB VA). */
    const val SINGLE_SESSION_MAX_BYTES: Long = 2_600_000_000L

    /** One session cannot hold a big f16 KV cache on top of the weights. */
    const val SINGLE_SESSION_MAX_CONTEXT: Int = 4_096

    /** Two Hexagon sessions need a 12 GB-class phone (adb/CLI only today). */
    const val TWO_SESSION_MIN_RAM_MB: Int = 10_240

    /** Below this the model should not be run at all. */
    const val MIN_RAM_MB: Int = 2_048

    data class Device(
        val socModel: String = "",
        val socManufacturer: String = "",
        val totalRamMb: Int = 0,
        val abis: List<String> = emptyList(),
        val nativeAvailable: Boolean = false,
    )

    fun isArm64(device: Device): Boolean = device.abis.any { it == "arm64-v8a" }

    fun isQualcomm(device: Device): Boolean {
        val manufacturer = device.socManufacturer.trim()
        if (manufacturer.contains("Qualcomm", ignoreCase = true)) return true
        val soc = device.socModel.trim().uppercase()
        return listOf("SM", "SDM", "MSM", "QCM", "QRB", "QCS").any { soc.startsWith(it) }
    }

    /**
     * True when the device can actually open the one Hexagon session the app
     * uses: arm64 native bridge, Qualcomm SoC and enough RAM. [backendFor]
     * still checks the single-session model-size/context limits.
     */
    fun hexagonCapable(device: Device): Boolean =
        device.nativeAvailable &&
            isArm64(device) &&
            isQualcomm(device) &&
            device.totalRamMb >= MIN_RAM_MB

    fun backendFor(
        device: Device,
        modelSizeBytes: Long,
        contextTokens: Int,
    ): String {
        if (!hexagonCapable(device)) return CPU
        // A normal app gets ONE Hexagon session on a retail device: opening a
        // second virtual session fails with EACCES (measured on the Fold 6).
        // HTP2 stays available for adb/CLI development only.
        return if (modelSizeBytes <= SINGLE_SESSION_MAX_BYTES &&
            contextTokens <= SINGLE_SESSION_MAX_CONTEXT
        ) {
            HTP1
        } else {
            CPU
        }
    }

    /** Human-readable reason for the Settings card / logs. */
    fun describe(device: Device, backend: String): String = when (backend) {
        HTP1 -> "Hexagon NPU (1 session)"
        HTP2 -> "Hexagon NPU (2 sessions)"
        GPU -> "Adreno GPU (experimental)"
        else -> "CPU"
    }
}
