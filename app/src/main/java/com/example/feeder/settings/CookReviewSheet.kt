package com.example.feeder.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import com.example.feeder.ai.UserImagePolicy
import com.example.feeder.menu.MenuPolicy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Phase 3.1c - review one finished cook before anything is written.
 *
 * The profile summary can be edited, the profile itself toggled, and each
 * proposed menu item accepted, removed or moved to another category. Accept
 * commits the chosen parts atomically (each with its own Undo).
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
    var acceptProfile by remember {
        mutableStateOf(CookReviewPolicy.profileChanged(proposal))
    }
    var summary by remember { mutableStateOf(proposal.narrative) }
    var editingSummary by remember { mutableStateOf(false) }
    var accepted by remember(proposal.id) {
        mutableStateOf(CookReviewPolicy.allTopics(proposal))
    }
    var overrides by remember(proposal.id) {
        mutableStateOf<Map<String, String>>(emptyMap())
    }
    var categoryTarget by remember { mutableStateOf<MenuRebuildItem?>(null) }
    var showSkipped by remember { mutableStateOf(false) }

    val menuItems = proposal.menuOutput?.items.orEmpty()
    val grouped = remember(menuItems, overrides) {
        menuItems.groupBy { item ->
            overrides[UserImagePolicy.canonicalLabel(item.topic)]
                ?: item.category.trim().ifEmpty { MenuPolicy.UNCATEGORIZED_LABEL }
        }.toSortedMap(compareBy { it.lowercase() })
    }
    val canAccept = (acceptProfile && CookReviewPolicy.profileChanged(proposal)) ||
        accepted.isNotEmpty()

    Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text("Review cook", style = MaterialTheme.typography.titleLarge)
                            Text(
                                "${proposal.eats} eats · ${proposal.batches} batch(es) · " +
                                    "${proposal.millis / 1000}s · ${proposal.modelId}",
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
                                        acceptProfile = acceptProfile,
                                        acceptedTopics = accepted,
                                        categoryOverrides = overrides,
                                        summaryOverride = summary
                                            .takeIf { it.trim() != proposal.narrative.trim() },
                                    ),
                                )
                            },
                            enabled = !busy && canAccept,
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
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(key = "summary") {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ),
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "Your taste profile",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = { editingSummary = !editingSummary }) {
                                    Text(if (editingSummary) "Done" else "Edit")
                                }
                            }
                            if (editingSummary) {
                                OutlinedTextField(
                                    value = summary,
                                    onValueChange = { summary = it },
                                    modifier = Modifier.fillMaxWidth(),
                                    minLines = 6,
                                    supportingText = {
                                        Text("${summary.length}/${UserImagePolicy.MAX_SUMMARY_CHARS}")
                                    },
                                )
                            } else {
                                Text(summary, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }

                item(key = "profile-changes") {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "Apply the profile changes",
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.weight(1f),
                                )
                                Switch(
                                    checked = acceptProfile,
                                    onCheckedChange = { acceptProfile = it },
                                    enabled = CookReviewPolicy.profileChanged(proposal),
                                )
                            }
                            if (!CookReviewPolicy.profileChanged(proposal)) {
                                Text(
                                    "The model did not change the profile.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            for (line in proposal.profileChanges.take(12)) {
                                Text("• $line", style = MaterialTheme.typography.bodySmall)
                            }
                            if (proposal.profileSkipped.isNotEmpty()) {
                                TextButton(onClick = { showSkipped = !showSkipped }) {
                                    Text(
                                        if (showSkipped) {
                                            "Hide skipped"
                                        } else {
                                            "Show skipped (${proposal.profileSkipped.size})"
                                        },
                                    )
                                }
                                if (showSkipped) {
                                    for (line in proposal.profileSkipped.take(12)) {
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

                item(key = "menu-header") {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            "Proposed menu (${menuItems.size})",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            "Kept: ${proposal.menuPlan?.keptUser ?: 0} of your items · " +
                                "${proposal.menuPlan?.keptLocked ?: 0} locked · " +
                                "AI items replaced.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(
                                onClick = {
                                    accepted = menuItems.mapTo(LinkedHashSet()) {
                                        UserImagePolicy.canonicalLabel(it.topic)
                                    }
                                },
                            ) { Text("Select all") }
                            TextButton(onClick = { accepted = emptySet() }) {
                                Text("Clear")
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
                        val canonical = UserImagePolicy.canonicalLabel(item.topic)
                        val checked = canonical in accepted
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = checked,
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
                val canonical = UserImagePolicy.canonicalLabel(item.topic)
                overrides = if (category.isBlank()) {
                    overrides - canonical
                } else {
                    overrides + (canonical to category)
                }
            },
        )
    }
}

/** Local copy of the menu category editor (the Menu owns the persisted one). */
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

/** Small helper for the review header date, kept local to this screen. */
private fun cookTime(epochMs: Long): String = SimpleDateFormat(
    "MMM d, HH:mm",
    Locale.getDefault(),
).format(Date(epochMs))
