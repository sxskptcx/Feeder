package com.example.feeder.discovery.engine

import com.example.feeder.discovery.FallbackQueryPolicy
import com.example.feeder.discovery.PoolQuotaPolicy
import com.example.feeder.discovery.SourceWeightPolicy
import com.example.feeder.storage.MenuItemKind
import com.example.feeder.storage.StoredUserProfile
import kotlin.random.Random

enum class QueryOrigin {
    GENERIC_TOPIC,
    SCOPED_TOPIC,
    SCOPED_CREATOR,
    SCOPED_SUBREDDIT,
    SCOPED_REDDIT_USER,
    OPEN_DISCOVERY,
}

data class EngineQuery(
    val source: String,
    val text: String,
    val menuItemId: String,
    val menuItemLabel: String,
    val origin: QueryOrigin,
    val targetHandle: String = "",
    val sort: String = "",
    val timeWindow: String = "",
    val round: Int = 1,
)

data class PlatformPlan(
    val source: String,
    val targetQuota: Int,
    val genericQuota: Int,
    val explicitQuota: Int,
    /** Generic all-platform topic items eligible on this platform. */
    val genericItems: List<DiscoveryMenuItem>,
    /** Strictly platform-scoped items (creators, subreddits, scoped topics) for this platform only. */
    val explicitItems: List<DiscoveryMenuItem>,
    /** Number of wire search queries requested per round for this source. */
    val queryBudget: Int,
    /** True when the user's menu is empty and open discovery is active. */
    val openDiscovery: Boolean = false,
) {
    val searchableItems: List<DiscoveryMenuItem>
        get() = genericItems + explicitItems.filter {
            it.scopeKind == ScopeKind.SCOPED_TOPIC
        }
    val hasAnyItems: Boolean get() = genericItems.isNotEmpty() || explicitItems.isNotEmpty()
}

data class EnginePlan(
    val platforms: Map<String, PlatformPlan>,
    val targets: Map<String, Int>,
    val menuItems: List<DiscoveryMenuItem>,
    val openDiscovery: Boolean,
)

/**
 * Pure, deterministic routing/scoping planner. Category metadata never enters
 * (only [DiscoveryMenuItem] projections are accepted).
 */
object DiscoveryPlanner {

    fun queryBudgetFor(source: String, targetQuota: Int): Int {
        val q = targetQuota.coerceAtLeast(1)
        return when (source.uppercase()) {
            "YOUTUBE" -> (q + 2).coerceIn(4, 12)
            "TIKTOK" -> (q + 4).coerceIn(5, 14)
            "INSTAGRAM" -> q.coerceIn(2, 3)
            "X" -> (q + 2).coerceIn(4, 12)
            "REDDIT" -> 0 // Reddit fetches subreddit feeds, never post-search text.
            else -> (q + 2).coerceIn(4, 12)
        }
    }

    /**
     * Equal / randomized redistribution of [total] across [count] buckets.
     * Every bucket gets floor or ceil; remainder goes to a shuffled bucket
     * order so no item monopolizes or starves.
     */
    fun balancedCounts(total: Int, count: Int, random: Random): IntArray {
        if (count <= 0) return IntArray(0)
        val safeTotal = total.coerceAtLeast(0)
        val base = safeTotal / count
        val rem = safeTotal % count
        val result = IntArray(count) { base }
        if (rem > 0) {
            val order = (0 until count).shuffled(random)
            for (i in 0 until rem) result[order[i]] += 1
        }
        return result
    }

    fun plan(
        profile: StoredUserProfile,
        weights: Map<String, Double>,
        totalTarget: Int = PoolQuotaPolicy.TOTAL,
        random: Random = Random.Default,
    ): EnginePlan = planItems(
        items = DiscoveryMenuProjection.from(profile),
        weights = weights,
        totalTarget = totalTarget,
        random = random,
    )

    fun planItems(
        items: List<DiscoveryMenuItem>,
        weights: Map<String, Double>,
        totalTarget: Int = PoolQuotaPolicy.TOTAL,
        random: Random = Random.Default,
    ): EnginePlan {
        val sanitizedWeights = SourceWeightPolicy.sanitize(weights)
        val targets = PoolQuotaPolicy.targets(sanitizedWeights, totalTarget)
        val active = sanitizedWeights.filterValues { it > 0.0 }.keys
        val eligible = items.filter { it.weight > 0.0 }
        val generic = eligible.filter { it.scopeKind == ScopeKind.GENERIC_TOPIC }
        val open = eligible.isEmpty()
        val platforms = LinkedHashMap<String, PlatformPlan>()
        for (source in SourceWeightPolicy.SOURCES) {
            val target = targets[source] ?: 0
            if (source !in active || target <= 0) {
                platforms[source] = PlatformPlan(source, 0, 0, 0, emptyList(), emptyList(), 0)
                continue
            }
            val explicit = eligible.filter { !it.isGeneric && it.appliesTo(source) }
            val openItems = if (open) openDiscoveryItems(random) else emptyList()
            val genericForSource = if (open) openItems else generic
            val (genQuota, expQuota) = splitQuota(target, genericForSource.size, explicit.size)
            val queries = if (open) queryBudgetFor(source, target) else queryBudgetFor(source, target)
            platforms[source] = PlatformPlan(
                source = source,
                targetQuota = target,
                genericQuota = genQuota,
                explicitQuota = expQuota,
                genericItems = genericForSource,
                explicitItems = explicit,
                queryBudget = queries,
                openDiscovery = open,
            )
        }
        return EnginePlan(
            platforms = platforms,
            targets = targets,
            menuItems = items,
            openDiscovery = open,
        )
    }

    private fun splitQuota(target: Int, genericCount: Int, explicitCount: Int): Pair<Int, Int> {
        if (genericCount > 0 && explicitCount == 0) return target to 0
        if (genericCount == 0 && explicitCount > 0) return 0 to target
        if (genericCount == 0 && explicitCount == 0) return 0 to 0
        if (target <= 1) return 1 to 0
        val total = genericCount + explicitCount
        var explicitQuota = (target.toDouble() * explicitCount / total).toInt()
        explicitQuota = explicitQuota.coerceIn(1, target - 1)
        return (target - explicitQuota) to explicitQuota
    }

    /**
     * Empty-menu open discovery topics (the ONLY place the legacy keyword pool
     * is used; never reached for small non-empty menus).
     */
    private fun openDiscoveryItems(random: Random): List<DiscoveryMenuItem> {
        val pool = runCatching {
            FallbackQueryPolicy.expandedPool(0.5, 0.5)
        }.getOrDefault(emptyList())
        if (pool.isEmpty()) return emptyList()
        val picked = pool.shuffled(random).distinctBy { it.lowercase() }.take(10)
        return picked.mapIndexed { idx, topic ->
            DiscoveryMenuItem(
                id = "open_${idx}_${topic.lowercase().hashCode()}",
                label = topic,
                topic = topic,
                weight = 0.5,
                kind = MenuItemKind.TOPIC,
                platform = null,
                targetHandle = "",
                scopedThemes = emptyList(),
                subredditQueries = emptyList(),
                searchInSubreddits = false,
            )
        }
    }

    fun originOf(item: DiscoveryMenuItem): QueryOrigin = when (item.scopeKind) {
        ScopeKind.GENERIC_TOPIC -> QueryOrigin.GENERIC_TOPIC
        ScopeKind.SCOPED_TOPIC -> QueryOrigin.SCOPED_TOPIC
        ScopeKind.CREATOR -> QueryOrigin.SCOPED_CREATOR
        ScopeKind.SUBREDDIT -> QueryOrigin.SCOPED_SUBREDDIT
        ScopeKind.REDDIT_USER -> QueryOrigin.SCOPED_REDDIT_USER
    }

    /** Lookup the owner label for a query text in a platform plan (for provenance/funnel). */
    fun menuItemForQuery(plan: PlatformPlan, queryText: String): DiscoveryMenuItem? {
        val norm = queryText.trim().lowercase()
        return plan.searchableItems.firstOrNull { item ->
            val topic = item.topic.trim().lowercase()
            norm == topic || norm.startsWith("$topic ")
        }
    }
}
