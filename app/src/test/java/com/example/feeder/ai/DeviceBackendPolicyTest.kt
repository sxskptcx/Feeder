package com.example.feeder.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceBackendPolicyTest {

    private fun fold() = DeviceBackendPolicy.Device(
        socModel = "SM8650",
        socManufacturer = "Qualcomm",
        totalRamMb = 11_381,
        abis = listOf("arm64-v8a", "armeabi-v7a"),
        nativeAvailable = true,
    )

    @Test
    fun qualcommDetection() {
        assertTrue(DeviceBackendPolicy.isQualcomm(fold()))
        assertTrue(
            DeviceBackendPolicy.isQualcomm(
                DeviceBackendPolicy.Device(socModel = "SDM845"),
            ),
        )
        assertFalse(
            DeviceBackendPolicy.isQualcomm(
                DeviceBackendPolicy.Device(socModel = "Exynos 2400", socManufacturer = "Samsung"),
            ),
        )
        assertFalse(DeviceBackendPolicy.isQualcomm(DeviceBackendPolicy.Device()))
    }

    @Test
    fun foldUsesHexagon() {
        assertEquals(
            DeviceBackendPolicy.HTP1,
            DeviceBackendPolicy.backendFor(fold(), ModelCatalog.QWEN3_0_6B.sizeBytes, 4096),
        )
        assertEquals(
            DeviceBackendPolicy.HTP1,
            DeviceBackendPolicy.backendFor(
                fold(),
                ModelCatalog.QWEN3_4B_ABLITERATED.sizeBytes,
                4096,
            ),
        )
        // Only one Hexagon session is available to a normal app: the 8B and
        // any 8k-context model fall back to the CPU.
        assertEquals(
            DeviceBackendPolicy.CPU,
            DeviceBackendPolicy.backendFor(fold(), ModelCatalog.QWEN3_8B.sizeBytes, 4096),
        )
        assertEquals(
            DeviceBackendPolicy.CPU,
            DeviceBackendPolicy.backendFor(
                fold(),
                ModelCatalog.QWEN3_4B_ABLITERATED.sizeBytes,
                8192,
            ),
        )
    }

    @Test
    fun emulatorStaysOnCpu() {
        val emulator = DeviceBackendPolicy.Device(
            socModel = "ranchu",
            socManufacturer = "unknown",
            totalRamMb = 12_288,
            abis = listOf("x86_64"),
            nativeAvailable = true,
        )
        assertEquals(
            DeviceBackendPolicy.CPU,
            DeviceBackendPolicy.backendFor(emulator, ModelCatalog.QWEN3_0_6B.sizeBytes, 4096),
        )
    }

    @Test
    fun nonQualcommArm64StaysOnCpu() {
        val exynos = DeviceBackendPolicy.Device(
            socModel = "Exynos 2400",
            socManufacturer = "Samsung",
            totalRamMb = 12_288,
            abis = listOf("arm64-v8a"),
            nativeAvailable = true,
        )
        assertEquals(
            DeviceBackendPolicy.CPU,
            DeviceBackendPolicy.backendFor(exynos, ModelCatalog.QWEN3_4B_ABLITERATED.sizeBytes, 8192),
        )
    }

    @Test
    fun noNativeBridgeStaysOnCpu() {
        val noBridge = fold().copy(nativeAvailable = false)
        assertEquals(
            DeviceBackendPolicy.CPU,
            DeviceBackendPolicy.backendFor(noBridge, ModelCatalog.QWEN3_0_6B.sizeBytes, 4096),
        )
    }

    @Test
    fun aBigModelOnALowRamPhoneStaysOnCpu() {
        val lowRam = fold().copy(totalRamMb = 4096)
        assertEquals(
            DeviceBackendPolicy.CPU,
            DeviceBackendPolicy.backendFor(lowRam, ModelCatalog.QWEN3_8B.sizeBytes, 4096),
        )
    }

    @Test
    fun describeIsHumanReadable() {
        assertEquals("Hexagon NPU (1 session)", DeviceBackendPolicy.describe(fold(), "htp1"))
        assertEquals("Hexagon NPU (2 sessions)", DeviceBackendPolicy.describe(fold(), "htp2"))
        assertEquals("CPU", DeviceBackendPolicy.describe(fold(), "cpu"))
        assertEquals("Adreno GPU (experimental)", DeviceBackendPolicy.describe(fold(), "gpu"))
    }
}
