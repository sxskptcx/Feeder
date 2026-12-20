package com.example.feeder.discovery

/**
 * Legacy aliases for the discovery pool contract; live sizing/quotas are
 * implemented in [PoolQuotaPolicy]. Kept because [PoolTargets] (DiscoveryWorker)
 * and the UI read these names.
 */
object DiscoveryPolicy {

    const val LOW_WATER_MARK = PoolQuotaPolicy.LOW_WATER_MARK
    const val HIGH_WATER_MARK = PoolQuotaPolicy.TOTAL
    const val BATCH_SIZE = PoolQuotaPolicy.TOTAL
}
