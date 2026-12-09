package org.lyaaz.fuckgboard.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.lyaaz.fuckgboard.BaselinePackInfo
import org.lyaaz.fuckgboard.DuplicateSourcePrompt
import org.lyaaz.fuckgboard.R
import org.lyaaz.fuckgboard.SourcePreviewUiState
import org.lyaaz.fuckgboard.store.BuildPolicy
import org.lyaaz.fuckgboard.store.BuildRecipe
import org.lyaaz.fuckgboard.store.FixedCostTier
import org.lyaaz.fuckgboard.store.RecipeSource
import org.lyaaz.fuckgboard.store.SourceFormat
import org.lyaaz.fuckgboard.store.SourceSkipReason
import org.lyaaz.ui.PreferenceGroup
import org.lyaaz.ui.SettingsList
import org.lyaaz.ui.SettingsLoading
import org.lyaaz.ui.SettingsSearchField
import org.lyaaz.ui.TextFieldPreference

private enum class BudgetPreset(val value: Int?) {
    ZERO(0),
    CONSERVATIVE(50_000),
    RECOMMENDED(100_000),
    UNLIMITED(-1),
    CUSTOM(null),
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BuildStudioScreen(
    baseline: BaselinePackInfo?,
    recipe: BuildRecipe,
    importingSources: Boolean,
    duplicatePrompt: DuplicateSourcePrompt?,
    sourcePreview: SourcePreviewUiState,
    onBack: () -> Unit,
    onAddSources: () -> Unit,
    onToggleSource: (String, Boolean) -> Unit,
    onMoveSource: (String, Int) -> Unit,
    onRemoveSource: (String) -> Unit,
    onSetFixedCostTier: (String, FixedCostTier?) -> Unit,
    onPreviewSource: (String) -> Unit,
    onPreviewQueryChange: (String) -> Unit,
    onClosePreview: () -> Unit,
    onResolveDuplicate: (replaceExisting: Boolean) -> Unit,
    onDismissDuplicate: () -> Unit,
    onUpdatePolicy: (BuildPolicy) -> Unit,
    onStartBuild: () -> Unit,
) {
    val activeSources = recipe.activeSources
    val canBuild = baseline != null && baseline.hasRequiredCompileFiles && activeSources.isNotEmpty() && !importingSources
    val totalRawEntries = activeSources.sumOf {
        if (it.fixedCostTier != null) it.profile.readingPresent else it.profile.validWeights
    }
    var tierDialogSourceId by remember { mutableStateOf<String?>(null) }
    val tierDialogSource = tierDialogSourceId?.let { id -> recipe.sources.firstOrNull { it.id == id } }

    var customBudgetMode by rememberSaveable {
        mutableStateOf(recipe.policy.maxNewWords !in listOf(0, 50_000, 100_000, -1))
    }
    var customBudgetText by rememberSaveable(recipe.policy.maxNewWords) {
        mutableStateOf(if (recipe.policy.maxNewWords >= 0) recipe.policy.maxNewWords.toString() else "100000")
    }
    var minWeightText by rememberSaveable(recipe.policy.minWeight) {
        mutableStateOf(
            if (recipe.policy.minWeight == 0.0) "0"
            else recipe.policy.minWeight.toBigDecimal().stripTrailingZeros().toPlainString()
        )
    }

    val selectedPreset = if (customBudgetMode) {
        BudgetPreset.CUSTOM
    } else {
        BudgetPreset.entries.firstOrNull { it.value == recipe.policy.maxNewWords } ?: BudgetPreset.CUSTOM
    }

    AppPageScaffold(
        title = stringResource(R.string.studio_title),
        onBack = onBack,
        bottomBar = {
            Surface(
                tonalElevation = 3.dp,
                color = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = when {
                                baseline == null || !baseline.hasRequiredCompileFiles ->
                                    stringResource(R.string.studio_baseline_missing)
                                activeSources.isEmpty() ->
                                    stringResource(R.string.studio_footer_no_sources)
                                else ->
                                    stringResource(
                                        R.string.studio_footer_ready,
                                        activeSources.size,
                                        formatCount(totalRawEntries),
                                    )
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (canBuild) MaterialTheme.colorScheme.onSurfaceVariant
                            else MaterialTheme.colorScheme.error,
                        )
                        Button(
                            onClick = onStartBuild,
                            enabled = canBuild,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null)
                            Spacer(Modifier.padding(horizontal = 4.dp))
                            Text(stringResource(R.string.studio_start_build))
                        }
                    }
                }
            }
        },
    ) {
        SettingsList {
            // 1. Target official baseline card
            item(key = "baseline") {
                PreferenceGroup(highlighted = baseline?.hasRequiredCompileFiles == true) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.studio_baseline_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                        if (baseline != null && baseline.hasRequiredCompileFiles) {
                            val mainSize = baseline.files["pinyin_system_dictionary"]?.sizeBytes ?: 0L
                            Text(
                                text = stringResource(
                                    R.string.studio_baseline_meta,
                                    baseline.packDir,
                                    formatBytes(mainSize),
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        } else {
                            Text(
                                text = stringResource(R.string.studio_baseline_missing),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }

            // 2. Rime sources header + Add button
            item(key = "sources_header") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.studio_sources_header),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onAddSources, enabled = !importingSources) {
                        Icon(Icons.Default.Add, contentDescription = null)
                        Text(stringResource(R.string.studio_add_sources))
                    }
                }
            }

            if (importingSources) {
                item(key = "importing_sources") {
                    SettingsLoading(stringResource(R.string.studio_importing_sources))
                }
            }

            if (recipe.sources.isEmpty() && !importingSources) {
                item(key = "sources_empty") {
                    PreferenceGroup {
                        Text(
                            text = stringResource(R.string.studio_sources_empty),
                            modifier = Modifier.padding(16.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else if (recipe.sources.isNotEmpty()) {
                item(key = "sources_list") {
                    PreferenceGroup {
                        recipe.sources.forEachIndexed { index, source ->
                            SourceItemRow(
                                source = source,
                                canMoveUp = index > 0,
                                canMoveDown = index < recipe.sources.lastIndex,
                                enabled = !importingSources,
                                onToggle = { checked -> onToggleSource(source.id, checked) },
                                onMoveUp = { onMoveSource(source.id, -1) },
                                onMoveDown = { onMoveSource(source.id, +1) },
                                onRemove = { onRemoveSource(source.id) },
                                onPreview = { onPreviewSource(source.id) },
                                onConfigureTier = { tierDialogSourceId = source.id },
                            )
                            if (index < recipe.sources.lastIndex) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                                )
                            }
                        }
                    }
                }
            }

            // 3. Policy section
            item(key = "policy_header") {
                Text(
                    text = stringResource(R.string.studio_policy_header),
                    modifier = Modifier.padding(start = 4.dp, top = 8.dp, bottom = 2.dp),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            item(key = "budget") {
                PreferenceGroup {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.studio_budget_title),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            BudgetPreset.entries.forEach { preset ->
                                val labelRes = when (preset) {
                                    BudgetPreset.ZERO -> R.string.studio_budget_zero
                                    BudgetPreset.CONSERVATIVE -> R.string.studio_budget_50k
                                    BudgetPreset.RECOMMENDED -> R.string.studio_budget_100k
                                    BudgetPreset.UNLIMITED -> R.string.studio_budget_unlimited
                                    BudgetPreset.CUSTOM -> R.string.studio_budget_custom
                                }
                                FilterChip(
                                    selected = selectedPreset == preset,
                                    onClick = {
                                        if (preset == BudgetPreset.CUSTOM) {
                                            customBudgetMode = true
                                        } else {
                                            customBudgetMode = false
                                            onUpdatePolicy(recipe.policy.copy(maxNewWords = preset.value!!))
                                        }
                                    },
                                    label = { Text(stringResource(labelRes)) },
                                )
                            }
                        }
                        if (selectedPreset == BudgetPreset.CUSTOM) {
                            TextFieldPreference(
                                title = stringResource(R.string.studio_budget_custom_label),
                                value = customBudgetText,
                                keyboardType = KeyboardType.Number,
                                onValueChange = { input ->
                                    customBudgetText = input.filter { it.isDigit() }
                                    val parsed = customBudgetText.toIntOrNull()
                                    if (parsed != null && parsed >= 0) {
                                        onUpdatePolicy(recipe.policy.copy(maxNewWords = parsed))
                                    }
                                },
                            )
                        }
                        Text(
                            text = stringResource(R.string.studio_budget_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // Collapsible advanced policy options
            item(key = "advanced") {
                ExpandableSection(
                    title = stringResource(R.string.studio_advanced_title, minWeightText),
                ) {
                    TextFieldPreference(
                        title = stringResource(R.string.studio_min_weight_title),
                        summary = stringResource(R.string.studio_min_weight_summary),
                        value = minWeightText,
                        keyboardType = KeyboardType.Decimal,
                        onValueChange = { input ->
                            minWeightText = input
                            val parsed = input.trim().toDoubleOrNull()
                            if (parsed != null && parsed.isFinite() && parsed >= 0.0) {
                                onUpdatePolicy(recipe.policy.copy(minWeight = parsed))
                            }
                        },
                    )
                }
            }

            item(key = "bottom_space") {
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    val previewSource = sourcePreview.sourceId?.let { id -> recipe.sources.firstOrNull { it.id == id } }
    if (previewSource != null) {
        SourcePreviewDialog(
            source = previewSource,
            previewState = sourcePreview,
            onQueryChange = onPreviewQueryChange,
            onSetPriority = {
                onClosePreview()
                tierDialogSourceId = previewSource.id
            },
            onDismiss = onClosePreview,
        )
    }

    if (tierDialogSource != null) {
        FixedTierDialog(
            source = tierDialogSource,
            onSelect = { tier ->
                onSetFixedCostTier(tierDialogSource.id, tier)
                tierDialogSourceId = null
            },
            onDismiss = { tierDialogSourceId = null },
        )
    }

    if (duplicatePrompt != null) {
        AlertDialog(
            onDismissRequest = onDismissDuplicate,
            title = { Text(stringResource(R.string.studio_duplicate_title)) },
            text = { Text(stringResource(R.string.studio_duplicate_message, duplicatePrompt.displayName)) },
            confirmButton = {
                TextButton(onClick = { onResolveDuplicate(true) }) {
                    Text(stringResource(R.string.studio_duplicate_replace))
                }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = onDismissDuplicate) {
                        Text(stringResource(R.string.dictionary_cancel))
                    }
                    TextButton(onClick = { onResolveDuplicate(false) }) {
                        Text(stringResource(R.string.studio_duplicate_keep_both))
                    }
                }
            },
        )
    }
}

@Composable
private fun SourcePreviewDialog(
    source: RecipeSource,
    previewState: SourcePreviewUiState,
    onQueryChange: (String) -> Unit,
    onSetPriority: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = source.displayName,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!source.profile.metaTitle.isNullOrBlank() && source.profile.metaTitle != source.displayName) {
                    Text(
                        text = source.profile.metaTitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SettingsSearchField(
                    query = previewState.query,
                    onQueryChange = onQueryChange,
                    label = stringResource(R.string.preview_search_hint),
                )
                when {
                    previewState.loading -> Box(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.5.dp)
                    }
                    previewState.error != null -> Text(
                        text = previewState.error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    previewState.entries.isEmpty() -> Text(
                        text = stringResource(R.string.preview_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    else -> {
                        LazyColumn(
                            modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            items(previewState.entries) { item ->
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = item.text,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (item.reading.isNotEmpty()) {
                                            Text(
                                                text = item.reading,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    val weightText = item.weight?.toBigDecimal()?.stripTrailingZeros()?.toPlainString() ?: "—"
                                    Text(
                                        text = weightText,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(start = 8.dp),
                                    )
                                }
                                HorizontalDivider(
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                                )
                            }
                        }
                        Text(
                            text = if (previewState.truncated) {
                                stringResource(R.string.preview_footer_truncated, previewState.entries.size)
                            } else {
                                stringResource(R.string.preview_footer_full, formatCount(previewState.entries.size))
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.preview_close))
            }
        },
        dismissButton = {
            if (source.profile.supportsFixedCost) {
                TextButton(onClick = onSetPriority) {
                    Text(stringResource(R.string.preview_set_priority))
                }
            }
        },
    )
}

@Composable
private fun FixedTierDialog(
    source: RecipeSource,
    onSelect: (FixedCostTier?) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.tier_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.tier_dialog_hint, source.displayName),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val options = listOf(
                    Triple(FixedCostTier.LOW_SUPPLEMENT, R.string.tier_low_title, R.string.tier_low_desc),
                    Triple(FixedCostTier.MEDIUM_NORMAL, R.string.tier_medium_title, R.string.tier_medium_desc),
                    Triple(FixedCostTier.HIGH_PERSONAL, R.string.tier_high_title, R.string.tier_high_desc),
                )
                for ((tier, titleRes, descRes) in options) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(tier) }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        RadioButton(
                            selected = source.fixedCostTier == tier,
                            onClick = { onSelect(tier) },
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(titleRes),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = stringResource(descRes),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (source.fixedCostTier != null) {
                TextButton(onClick = { onSelect(null) }) {
                    Text(stringResource(R.string.tier_clear_auto))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.dictionary_cancel))
            }
        },
    )
}

@Composable
private fun tierShortLabel(tier: FixedCostTier): String = stringResource(
    when (tier) {
        FixedCostTier.LOW_SUPPLEMENT -> R.string.tier_short_low
        FixedCostTier.MEDIUM_NORMAL -> R.string.tier_short_medium
        FixedCostTier.HIGH_PERSONAL -> R.string.tier_short_high
    }
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceItemRow(
    source: RecipeSource,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onRemove: () -> Unit,
    onPreview: () -> Unit,
    onConfigureTier: () -> Unit,
) {
    val usable = source.profile.usable
    val fixedTier = source.fixedCostTier
    val canEnable = usable || (source.profile.supportsFixedCost && fixedTier != null)
    val canPreview = source.profile.entries > 0 && source.profile.skipReason != SourceSkipReason.SCHEMA_ERROR
    val formatLabel = stringResource(
        when (source.format) {
            SourceFormat.RIME_YAML -> R.string.format_badge_rime
            SourceFormat.SOGOU_SCEL -> R.string.format_badge_scel
            SourceFormat.PLAIN_TEXT -> R.string.format_badge_text
        }
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (canPreview) Modifier.clickable(enabled = enabled, onClick = onPreview) else Modifier)
            .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = source.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    color = if (canEnable) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!source.profile.metaTitle.isNullOrBlank() && source.profile.metaTitle != source.displayName) {
                    Text(
                        text = source.profile.metaTitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    StatusBadge(formatLabel, StatusTone.NEUTRAL)
                    when {
                        fixedTier != null -> StatusBadge(
                            stringResource(R.string.tier_badge_format, tierShortLabel(fixedTier)),
                            StatusTone.POSITIVE,
                        )
                        !usable -> StatusBadge(stringResource(R.string.badge_skipped), StatusTone.WARNING)
                    }
                }
                val summary = when {
                    fixedTier != null -> stringResource(
                        R.string.studio_source_fixed_usable,
                        formatCount(source.profile.readingPresent),
                        formatBytes(source.sizeBytes),
                    )
                    source.profile.skipReason == null -> stringResource(
                        R.string.studio_source_usable,
                        formatCount(source.profile.validWeights),
                        formatBytes(source.sizeBytes),
                    )
                    source.profile.skipReason == SourceSkipReason.CONSTANT_WEIGHTS -> stringResource(
                        R.string.studio_skip_constant,
                        source.profile.constantWeightValue?.toBigDecimal()?.stripTrailingZeros()?.toPlainString() ?: "—",
                    )
                    source.profile.skipReason == SourceSkipReason.SEQUENTIAL_WEIGHTS -> stringResource(
                        R.string.studio_skip_sequential,
                        formatCount(source.profile.validWeights),
                    )
                    source.profile.skipReason == SourceSkipReason.TOO_FEW_ENTRIES -> stringResource(
                        R.string.studio_skip_too_few,
                        source.profile.validWeights,
                    )
                    source.profile.skipReason == SourceSkipReason.NO_READING ->
                        stringResource(R.string.studio_skip_no_reading)
                    source.profile.skipReason == SourceSkipReason.NO_VALID_WEIGHTS ->
                        stringResource(R.string.studio_skip_no_weights)
                    else -> stringResource(
                        R.string.studio_skip_schema,
                        source.profile.schemaError.orEmpty(),
                    )
                }
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (canEnable) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.error,
                )
            }
            if (canEnable) {
                Switch(
                    checked = source.enabled,
                    enabled = enabled,
                    onCheckedChange = onToggle,
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FlowRow(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (canPreview) {
                    TextButton(onClick = onPreview, enabled = enabled) {
                        Text(stringResource(R.string.preview_action))
                    }
                }
                if (source.profile.supportsFixedCost) {
                    TextButton(onClick = onConfigureTier, enabled = enabled) {
                        Text(
                            if (fixedTier != null) {
                                stringResource(R.string.tier_action_change, tierShortLabel(fixedTier))
                            } else {
                                stringResource(R.string.tier_action_set)
                            }
                        )
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onMoveUp, enabled = enabled && canMoveUp) {
                    Icon(Icons.Default.KeyboardArrowUp, contentDescription = stringResource(R.string.studio_move_up))
                }
                IconButton(onClick = onMoveDown, enabled = enabled && canMoveDown) {
                    Icon(Icons.Default.KeyboardArrowDown, contentDescription = stringResource(R.string.studio_move_down))
                }
                IconButton(onClick = onRemove, enabled = enabled) {
                    Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.studio_remove_source))
                }
            }
        }
    }
}
