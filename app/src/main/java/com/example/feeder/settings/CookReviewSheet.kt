package com.example.feeder.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.feeder.ai.CookProposal
import com.example.feeder.ai.CookReview
import com.example.feeder.ai.CookReviewPolicy
import com.example.feeder.ai.MenuRebuildItem
import com.example.feeder.menu.LabelPolicy
import com.example.feeder.menu.MenuPolicy

/**
 * Phase 3.1f - review one finished cook before it is written.
 *
 * The cook has no taste profile any more: the only result is the proposed
 * menu. Each item can be accepted, removed or moved to another category.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CookReviewSheet(
    proposal: CookProposal,
    busy: Boolean,
    onAccept: (CookReview) -> Unit,
    onReject: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val menuItems = remember(proposal.id) {
        CookReviewPolicy.applicableItems(proposal)
    }
    var accepted by remember(proposal.id) {
        mutableStateOf<Set<String>>(
            menuItems.mapTo(LinkedHashSet()) { LabelPolicy.canonicalLabel(it.topic) },
        )
    }
    var overrides by remember(proposal.id) {
        mutableStateOf<Map<String, String>>(emptyMap())
    }
    var categoryTarget by remember { mutableStateOf<MenuRebuildItem?>(null) }

    val supportUpdates = remember(proposal.id, proposal.matchedSupport) {
        proposal.matchedSupport.entries.mapNotNull { (id, delta) ->
            val item = proposal.menuBefore.menuItems.firstOrNull { it.id == id }
            item?.let { it.topic to delta }
        }
    }
    val canApply = accepted.isNotEmpty() || supportUpdates.isNotEmpty()
    val grouped = remember(menuItems, overrides) {
        menuItems.groupBy { item ->
            overrides[LabelPolicy.canonicalLabel(item.topic)]
                ?: item.category.trim().ifEmpty { MenuPolicy.UNCATEGORIZED_LABEL }
        }.toSortedMap(compareBy { it.lowercase() })
    }

    Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text("Review cook", style = MaterialTheme.typography.titleLarge)
                            Text(
                                "${proposal.eats} eats · ${proposal.millis / 1000}s · " +
                                    proposal.modelId,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = onReject) {
                            Icon(Icons.Default.Close, contentDescription = "Reject cook")
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background,
                    ),
                )
            },
            bottomBar = {
                Surface(color = MaterialTheme.colorScheme.surfaceContainer, tonalElevation = 3.dp) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        OutlinedButton(
                            onClick = onReject,
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                        ) { Text("Reject") }
                        Button(
                            onClick = {
                                onAccept(
                                    CookReview(
                                        acceptedTopics = accepted,
                                        categoryOverrides = overrides,
                                    ),
                                )
                            },
                            enabled = !busy && canApply,
                            modifier = Modifier.weight(1f),
                        ) { Text(if (busy) "Applying…" else "Accept") }
                    }
                }
            },
        ) { innerPadding ->
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "header") {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                if (menuItems.isEmpty() && supportUpdates.isNotEmpty()) {
                                    "Matched existing menu items (${supportUpdates.size})"
                                } else {
                                    "Proposed menu (${menuItems.size})"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                if (menuItems.isEmpty() && supportUpdates.isNotEmpty()) {
                                    "No model call needed - new eats matched your existing menu."
                                } else {
                                    val plan = proposal.menuPlan
                                    buildString {
                                        append("Kept: ${plan?.keptUser ?: 0} USER · ${plan?.keptLocked ?: 0} locked")
                                        if ((plan?.keptExisting ?: 0) > 0) {
                                            append(" · ${plan?.keptExisting} already in menu")
                                        }
                                        if ((plan?.updated ?: 0) > 0) {
                                            append(" · ${plan?.updated} updated")
                                        }
                                    }
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (menuItems.isNotEmpty()) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(
                                        onClick = {
                                            accepted = menuItems.mapTo(LinkedHashSet()) {
                                                LabelPolicy.canonicalLabel(it.topic)
                                            }
                                        },
                                    ) { Text("Select all") }
                                    TextButton(onClick = { accepted = emptySet() }) {
                                        Text("Clear")
                                    }
                                }
                            }
                            if (supportUpdates.isNotEmpty()) {
                                Text(
                                    "Support updates from new eats",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                                for ((topic, delta) in supportUpdates) {
                                    Text(
                                        "+$delta · $topic",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        }
                    }
                }

                for ((category, items) in grouped) {
                    item(key = "cat:$category") {
                        Text(
                            category,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    items(items, key = { "item:${it.topic.lowercase()}" }) { item ->
                        val canonical = LabelPolicy.canonicalLabel(item.topic)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = canonical in accepted,
                                onCheckedChange = { value ->
                                    accepted = if (value) {
                                        accepted + canonical
                                    } else {
                                        accepted - canonical
                                    }
                                },
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    item.topic,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    (if (item.subcategory.isBlank()) "" else "${item.subcategory} · ") +
                                        "portion ${item.portion} · ${(item.weight * 100).toInt()}%",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            TextButton(onClick = { categoryTarget = item }) {
                                Text(
                                    overrides[canonical] ?: item.category.ifBlank {
                                        MenuPolicy.UNCATEGORIZED_LABEL
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        HorizontalDivider()
                    }
                }

                if (proposal.menuSkipped.isNotEmpty()) {
                    item(key = "menu-skipped") {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                "Menu notes",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            for (line in proposal.menuSkipped.take(8)) {
                                Text(
                                    "– $line",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    categoryTarget?.let { item ->
        CategoryEditDialog(
            item = item,
            categories = grouped.keys.filter { it != MenuPolicy.UNCATEGORIZED_LABEL },
            onDismiss = { categoryTarget = null },
            onSave = { category ->
                categoryTarget = null
                val canonical = LabelPolicy.canonicalLabel(item.topic)
                overrides = if (category.isBlank()) {
                    overrides - canonical
                } else {
                    overrides + (canonical to category)
                }
            },
        )
    }
}

/** Category editor used by the review (the Menu owns the persisted one). */
@Composable
private fun CategoryEditDialog(
    item: MenuRebuildItem,
    categories: List<String>,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var category by remember { mutableStateOf(item.category) }
    val tooLong = category.length > MenuPolicy.MAX_CATEGORY_LENGTH
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Category for \"${item.topic}\"") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = category,
                    onValueChange = { category = it },
                    label = { Text("Category") },
                    singleLine = true,
                    isError = tooLong,
                    supportingText = {
                        Text(
                            if (tooLong) {
                                "Keep it under ${MenuPolicy.MAX_CATEGORY_LENGTH} characters"
                            } else {
                                "${category.length}/${MenuPolicy.MAX_CATEGORY_LENGTH}"
                            },
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                for (name in categories.take(12)) {
                    TextButton(onClick = { category = name }) {
                        Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(category.trim()) }, enabled = !tooLong) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
