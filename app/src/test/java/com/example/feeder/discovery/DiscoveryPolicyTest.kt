package com.example.feeder.discovery

import org.junit.Assert.assertEquals
import org.junit.Test

class DiscoveryPolicyTest {

    @Test
    fun `pool aliases match PoolQuotaPolicy`() {
        assertEquals(PoolQuotaPolicy.LOW_WATER_MARK, DiscoveryPolicy.LOW_WATER_MARK)
        assertEquals(PoolQuotaPolicy.TOTAL, DiscoveryPolicy.HIGH_WATER_MARK)
        assertEquals(PoolQuotaPolicy.TOTAL, DiscoveryPolicy.BATCH_SIZE)
    }
}
