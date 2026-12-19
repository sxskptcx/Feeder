package com.example.feeder.discovery

import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Phase 3.5a - the weighted query mix that replaces "a few hints from a word bank".
 *
 * One mix is built per Refeed / discovery run:
 *  - MENU queries come from menu items, weighted by item weight and the comfort dial;
 *  - ADJACENT queries twist a menu topic;
 *  - AI queries are the model's own seeds (any subject, including nonsense);
 *  - CHAOS queries are single letters, symbols, emoji or nonsense, only at the
 *    random end of the comfort dial.
 *
 * The comfort dial IS the menu share (0 = no menu influence, 1 = every query is
 * menu-derived); the rest is AI seeds, adjacent twists and chaos. No word bank
 * is involved: on a fresh install the AI seeds are the only filler.
 *
 * Pure JVM and deterministic for a given seed. The Query Lab displays the
 * output; nothing here touches the network.
 */
object QueryMixPolicy {

    const val MAX_QUERIES: Int = 100
    const val MAX_QUERY_CHARS: Int = 80

    /** Chaos share at 100% "chef's speciality" (pure randomness); 0 at full comfort. */
    const val CHAOS_AT_RANDOM: Double = 0.30

    const val REASON_MENU: String = "menu"
    const val REASON_ADJACENT: String = "adjacent"
    const val REASON_AI: String = "ai"
    const val REASON_CHAOS: String = "chaos"

    data class MenuSeed(
        val topic: String,
        val weight: Double = 1.0,
        val category: String = "",
    )

    data class Query(
        val text: String,
        /** Share of the mix, 0..1; all queries sum to 1. */
        val weight: Double,
        val reason: String,
    )

    data class Mix(val queries: List<Query>, val menuShare: Double, val chaosShare: Double) {
        fun byReason(reason: String): List<Query> = queries.filter { it.reason == reason }
    }

    private val LONG_WORDS = listOf("full episode", "documentary", "deep dive", "long form", "marathon")
    private val SHORT_WORDS = listOf("shorts", "clips", "quick", "highlights", "moments")
    private val GENERIC_WORDS = listOf("best", "explained", "history", "tutorial", "compilation", "reaction")
    private val ADJACENT_PREFIXES = listOf("similar to", "more like", "deep dive", "hidden gems", "why")

    /**
     * The chaos bank deliberately contains things that make no sense: the user
     * asked for the rare possibility of one character or nonsense.
     */
    private val CHAOS_BANK = listOf(
        "a", "x", "q", "z", "7", "?", "!", "#", "...", "??", "xd", "asdf",
        "lorem ipsum", "nothing", "why", "123", "🔥", "🐢", "ok", "hm", "404",
    )

    fun mix(
        menu: List<MenuSeed>,
        comfort: Double,
        formatMix: Double,
        blacklist: Collection<String> = emptyList(),
        aiSeeds: List<String> = emptyList(),
        count: Int = MAX_QUERIES,
        random: Random = Random(0),
    ): Mix {
        val total = count.coerceIn(1, MAX_QUERIES)
        val c = if (comfort.isFinite()) comfort.coerceIn(0.0, 1.0) else 0.5
        val format = if (formatMix.isFinite()) formatMix.coerceIn(0.0, 1.0) else 0.5
        val blocked = blacklist.map { it.trim().lowercase() }.filter { it.isNotEmpty() }

        fun allowed(text: String): Boolean {
            val lower = text.lowercase()
            return lower.isNotBlank() && blocked.none { lower.contains(it) }
        }

        // --- pools -------------------------------------------------------
        val formatWords = if (format >= 0.5) LONG_WORDS else SHORT_WORDS
        val menuPool = ArrayList<Pair<String, Double>>()
        for (seed in menu) {
            val topic = seed.topic.replace(Regex("\\s+"), " ").trim()
            if (topic.isEmpty()) continue
            val weight = if (seed.weight.isFinite()) {
                seed.weight.coerceIn(0.05, 1.0)
            } else {
                0.5
            }
            val forms = LinkedHashSet<String>()
            forms += topic
            forms += "$topic ${formatWords.random(random)}"
            forms += "$topic ${GENERIC_WORDS.random(random)}"
            if (seed.category.isNotBlank()) forms += "$topic ${seed.category.lowercase()}"
            for (form in forms) if (allowed(form)) menuPool += form to weight
        }
        val adjacentPool = ArrayList<String>()
        for (seed in menu.take(12)) {
            val topic = seed.topic.trim()
            if (topic.isEmpty()) continue
            for (prefix in ADJACENT_PREFIXES.shuffled(random).take(2)) {
                val text = "$prefix $topic"
                if (allowed(text)) adjacentPool += text
            }
        }
        val aiPool = aiSeeds.map { it.trim() }.filter { allowed(it) }.distinct()
        // Singles first (a one-character query must stay possible), then
        // nonsense pairs so a tiny menu can still fill a whole mix.
        val chaosPool = (
            CHAOS_BANK +
                CHAOS_BANK.flatMap { a -> CHAOS_BANK.take(8).map { b -> "$a $b" } }
            ).filter { allowed(it) }.distinct()

        // --- allocation --------------------------------------------------
        // The comfort dial is the menu share exactly (the user's contract:
        // 0% = as if there were no menu, 100% = every query is menu-derived).
        // Chaos only exists toward the random end.
        val chaosShare = CHAOS_AT_RANDOM * (1.0 - c)
        val menuShare = c
        val chaosCount = (chaosShare * total)
            .roundToInt()
            .coerceIn(0, total)
        val menuCount = (menuShare * total)
            .roundToInt()
            .coerceIn(0, total - chaosCount)
        val aiCount = minOf(aiPool.size, ((1.0 - chaosShare - menuShare) * total * 0.5)
            .roundToInt()
            .coerceAtLeast(0))
        val adjacentCount = (total - chaosCount - menuCount - aiCount).coerceAtLeast(0)

        val picked = ArrayList<Query>()
        val seen = HashSet<String>()

        fun pickMenu(want: Int): Int {
            var added = 0
            val pool = menuPool.toMutableList()
            repeat(want) {
                if (pool.isEmpty()) return@repeat
                val index = weightedIndex(pool.map { it.second }, random)
                val text = pool.removeAt(index).first
                if (seen.add(text.lowercase())) {
                    picked += Query(text, 0.0, REASON_MENU)
                    added++
                }
            }
            return added
        }

        fun pickPlain(pool: MutableList<String>, reason: String, want: Int): Int {
            var added = 0
            repeat(want) {
                if (pool.isEmpty()) return@repeat
                val text = pool.removeAt(random.nextInt(pool.size))
                if (seen.add(text.lowercase())) {
                    picked += Query(text, 0.0, reason)
                    added++
                }
            }
            return added
        }

        val menuAdded = pickMenu(menuCount)
        val aiMut = aiPool.toMutableList()
        val aiAdded = pickPlain(aiMut, REASON_AI, aiCount)
        val adjMut = adjacentPool.toMutableList()
        var adjAdded = pickPlain(adjMut, REASON_ADJACENT, adjacentCount)
        val chaosMut = chaosPool.toMutableList()
        var chaosAdded = pickPlain(chaosMut, REASON_CHAOS, chaosCount)

        // Fill any shortfall: menu, adjacent, AI seeds, then chaos.
        var missing = total - picked.size
        if (missing > 0) {
            val menuExtra = pickMenu(missing)
            missing = total - picked.size
            if (missing > 0) {
                val adjExtra = pickPlain(adjMut, REASON_ADJACENT, missing)
                missing = total - picked.size
                if (missing > 0) {
                    pickPlain(aiMut, REASON_AI, missing)
                    missing = total - picked.size
                }
                if (missing > 0) {
                    chaosAdded += pickPlain(chaosMut, REASON_CHAOS, missing)
                }
                adjAdded += adjExtra
            }
            if (menuExtra == 0 && picked.isEmpty()) {
                picked += Query("random", 0.0, REASON_CHAOS)
            }
        }

        // Reasons decide the mass; queries inside one reason share it equally.
        // The free share is split only among the reasons that exist, so a
        // missing one never inflates the menu share (comfort stays exact).
        val freeShare = (1.0 - chaosShare - menuShare).coerceAtLeast(0.0)
        val extraReasons = listOf(REASON_AI to aiAdded, REASON_ADJACENT to adjAdded)
            .filter { it.second > 0 }
            .map { it.first }
        val reasonShare = buildMap {
            put(REASON_MENU, menuShare)
            put(REASON_CHAOS, chaosShare)
            for (reason in extraReasons) put(reason, freeShare / extraReasons.size)
        }
        val counts = picked.groupingBy { it.reason }.eachCount()
        val raw = picked.map { query ->
            val share = reasonShare[query.reason] ?: 0.0
            val n = counts[query.reason] ?: 1
            query.copy(weight = if (n > 0) share / n else 0.0)
        }
        val sum = raw.sumOf { it.weight }
        val queries = if (sum > 0) {
            raw.map { it.copy(weight = it.weight / sum) }
        } else {
            raw.map { it.copy(weight = 1.0 / raw.size.coerceAtLeast(1)) }
        }
        return Mix(
            queries = queries,
            menuShare = queries.filter { it.reason == REASON_MENU }.sumOf { it.weight },
            chaosShare = queries.filter { it.reason == REASON_CHAOS }.sumOf { it.weight },
        )
    }

    private fun weightedIndex(weights: List<Double>, random: Random): Int {
        val total = weights.sumOf { it.coerceAtLeast(0.0) }
        if (total <= 0.0) return random.nextInt(weights.size)
        var target = random.nextDouble() * total
        for (index in weights.indices) {
            target -= weights[index].coerceAtLeast(0.0)
            if (target <= 0.0) return index
        }
        return weights.lastIndex
    }
}
