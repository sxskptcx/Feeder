package com.example.feeder.debug

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.example.feeder.FeederApplication
import com.example.feeder.discovery.GraphQueryPool
import com.example.feeder.discovery.GraphQueryProvider
import com.example.feeder.discovery.QueryLabComparison
import com.example.feeder.discovery.QueryLabReport
import com.example.feeder.discovery.QueryMixPolicy
import com.example.feeder.discovery.SourceQueryRouter
import com.example.feeder.discovery.mix
import com.example.feeder.discovery.route
import com.example.feeder.repository.FeedRepository
import com.example.feeder.settings.QueryLabCard
import com.example.feeder.settings.QueryLabHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DebugQueryLabHost : QueryLabHost {
    @Composable
    override fun QueryLabCard(repository: FeedRepository, app: FeederApplication?) {
        val scope = rememberCoroutineScope()
        var text by remember { mutableStateOf("") }
        var comparisonText by remember { mutableStateOf("") }
        var seed by remember { mutableStateOf("1") }
        var busy by remember { mutableStateOf(false) }
        QueryLabCard(
            text = text,
            seed = seed,
            busy = busy,
            onSeedChange = { seed = it },
            comparisonText = comparisonText,
            onPreview = {
                scope.launch {
                    busy = true
                    try {
                        val menu = repository.getUserProfile()
                        val allowedLanguages = repository.languageFilter()
                        val mixed = QueryMixPolicy.mix(
                            menu = menu.menuItems.map {
                                QueryMixPolicy.MenuSeed(
                                    topic = it.topic,
                                    weight = it.weight,
                                    category = it.category,
                                    subcategory = it.subcategory,
                                )
                            },
                            comfort = menu.comfortMix,
                            formatMix = menu.formatMix,
                            blacklist = repository.getBlacklistedTopics(),
                            popularityMix = menu.popularityMix,
                            random = kotlin.random.Random(seed.toIntOrNull() ?: 1),
                            allowedLanguages = allowedLanguages,
                        )
                        val plan = SourceQueryRouter.route(
                            mixed.queries,
                            repository.sourceWeights(),
                            allowedLanguages = allowedLanguages,
                        )
                        text = QueryLabReport.of(
                            mix = mixed,
                            routing = plan,
                            allowedLanguages = allowedLanguages,
                        ).text
                    } finally {
                        busy = false
                    }
                }
            },
            onCompareGraph = {
                scope.launch {
                    busy = true
                    try {
                        comparisonText = withContext(Dispatchers.IO) {
                            val menu = repository.getUserProfile()
                            val blacklist = repository.getBlacklistedTopics()
                            val weights = repository.sourceWeights()
                            val seedInt = seed.toIntOrNull() ?: 1
                            val holder = app?.entityGraph
                            val pool = if (holder == null) {
                                GraphQueryPool(fallbackReason = "missing")
                            } else {
                                GraphQueryProvider(
                                    openCore = { holder.existingOrNull()?.core },
                                    historyReader = { emptyList() },
                                    clock = { System.currentTimeMillis() },
                                ).planForProfile(
                                    profile = menu,
                                    blacklist = blacklist,
                                    targetCount = QueryMixPolicy.MAX_QUERIES,
                                    noveltyMix = menu.noveltyMix,
                                    nowMs = 0L,
                                    random = kotlin.random.Random(seedInt),
                                )
                            }
                            QueryLabComparison.compare(
                                menu = menu.menuItems.map {
                                    QueryMixPolicy.MenuSeed(
                                        topic = it.topic,
                                        weight = it.weight,
                                        category = it.category,
                                        subcategory = it.subcategory,
                                    )
                                },
                                comfort = menu.comfortMix,
                                formatMix = menu.formatMix,
                                blacklist = blacklist,
                                popularityMix = menu.popularityMix,
                                seed = seedInt,
                                graphPool = pool,
                                sourceWeights = weights,
                            ).text
                        }
                    } catch (error: Exception) {
                        Log.w("QueryLab", "Query comparison failed", error)
                        comparisonText = "Comparison failed: ${error.javaClass.simpleName}"
                    } finally {
                        busy = false
                    }
                }
            },
        )
    }
}
