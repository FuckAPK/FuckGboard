package org.lyaaz.fuckgboard.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.NumberFormat
import java.util.Locale
import org.lyaaz.fuckgboard.R
import org.lyaaz.fuckgboard.compiler.BuildStage
import org.lyaaz.fuckgboard.compiler.LookupInputMode
import org.lyaaz.fuckgboard.compiler.StaticCandidate
import org.lyaaz.fuckgboard.store.InstalledPatchMetadata
import org.lyaaz.ui.PreferenceGroup
import org.lyaaz.ui.SettingsSearchField

enum class StatusTone { POSITIVE, WARNING, ERROR, NEUTRAL }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppPageScaffold(
    title: String,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    floatingActionButton: @Composable () -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    snackbarHost: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    if (onBack != null) {
                        IconButton(onClick = onBack) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.nav_back),
                            )
                        }
                    }
                },
                actions = actions,
            )
        },
        floatingActionButton = floatingActionButton,
        bottomBar = bottomBar,
        snackbarHost = snackbarHost,
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Box(Modifier.widthIn(max = 720.dp).fillMaxSize()) {
                content()
            }
        }
    }
}

@Composable
internal fun StatusBadge(
    text: String,
    tone: StatusTone,
    modifier: Modifier = Modifier,
) {
    val (container, content) = when (tone) {
        StatusTone.POSITIVE -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
        StatusTone.WARNING -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        StatusTone.ERROR -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        StatusTone.NEUTRAL -> MaterialTheme.colorScheme.surfaceContainerHighest to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(999.dp),
        color = container,
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmall,
            color = content,
            maxLines = 1,
        )
    }
}

@Composable
internal fun StatusHeroCard(
    title: String,
    description: String,
    tone: StatusTone,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val (container, contentColor, icon) = when (tone) {
        StatusTone.POSITIVE -> Triple(
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer,
            Icons.Default.CheckCircle,
        )
        StatusTone.WARNING -> Triple(
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer,
            Icons.Default.Warning,
        )
        StatusTone.ERROR -> Triple(
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
            Icons.Default.Warning,
        )
        StatusTone.NEUTRAL -> Triple(
            MaterialTheme.colorScheme.surfaceContainerHigh,
            MaterialTheme.colorScheme.onSurface,
            Icons.Default.Info,
        )
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = container,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.padding(top = 2.dp),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        color = contentColor,
                    )
                    Text(
                        text = description,
                        style = MaterialTheme.typography.bodyMedium,
                        color = contentColor.copy(alpha = 0.88f),
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
                content = actions,
            )
        }
    }
}

@Composable
internal fun MetricGrid(items: List<Pair<String, String>>) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (row in items.chunked(2)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for ((label, value) in row) {
                    Surface(
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = value,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
                if (row.size == 1) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
internal fun ExpandableSection(
    title: String,
    initiallyExpanded: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(initiallyExpanded) }
    PreferenceGroup {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                content = content,
            )
        }
    }
}

@Composable
internal fun BuildStageList(
    currentStage: BuildStage?,
    completedStages: Set<BuildStage>,
    failedStage: BuildStage? = null,
    activeDetail: String? = null,
) {
    PreferenceGroup {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            for (stage in BuildStage.entries) {
                val isCompleted = stage in completedStages
                val isFailed = stage == failedStage
                val isCurrent = stage == currentStage && !isFailed
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(modifier = Modifier.size(22.dp), contentAlignment = Alignment.Center) {
                        when {
                            isFailed -> Icon(
                                Icons.Default.Close,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(20.dp),
                            )
                            isCompleted -> Icon(
                                Icons.Default.CheckCircle,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp),
                            )
                            isCurrent -> CircularProgressIndicator(
                                strokeWidth = 2.5.dp,
                                modifier = Modifier.size(18.dp),
                            )
                            else -> Surface(
                                modifier = Modifier.size(8.dp),
                                shape = RoundedCornerShape(999.dp),
                                color = MaterialTheme.colorScheme.outlineVariant,
                            ) {}
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stageTitle(stage),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (isCurrent || isFailed) FontWeight.Medium else FontWeight.Normal,
                            color = when {
                                isFailed -> MaterialTheme.colorScheme.error
                                isCompleted || isCurrent -> MaterialTheme.colorScheme.onSurface
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                        if (isCurrent && !activeDetail.isNullOrBlank()) {
                            Text(
                                text = activeDetail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun stageTitle(stage: BuildStage): String = stringResource(
    when (stage) {
        BuildStage.VERIFY_BASELINE -> R.string.run_stage_verify_baseline
        BuildStage.STAGE_INPUTS -> R.string.run_stage_stage_inputs
        BuildStage.CALIBRATE -> R.string.run_stage_calibrate
        BuildStage.MERGE_TRIE -> R.string.run_stage_merge
        BuildStage.VERIFY_OUTPUT -> R.string.run_stage_verify_output
    }
)

@Composable
internal fun BuildReportMetrics(metadata: InstalledPatchMetadata) {
    val stats = metadata.stats
    val deltaPercent = if (metadata.originalBytes > 0) {
        val pct = (metadata.outputBytes - metadata.originalBytes) * 100.0 / metadata.originalBytes
        String.format(Locale.US, "%+.1f%%", pct)
    } else ""
    MetricGrid(
        listOf(
            stringResource(R.string.metric_original_words) to formatCount(stats.originalWords),
            stringResource(R.string.metric_new_words) to "+${formatCount(stats.newWords)}",
            stringResource(R.string.metric_new_readings) to
                "+${formatCount(stats.existingWordNewReadings)} / +${formatCount(stats.newWordReadings)}",
            stringResource(R.string.metric_size_delta) to
                "${formatBytes(metadata.outputBytes)} ($deltaPercent)",
        )
    )
}

@Composable
internal fun BuildReportDetails(metadata: InstalledPatchMetadata) {
    val stats = metadata.stats
    if (metadata.calibrations.isNotEmpty()) {
        ExpandableSection(
            title = stringResource(R.string.detail_calibration_title, metadata.calibrations.size),
        ) {
            for (cal in metadata.calibrations) {
                val bucketLabel = stringResource(
                    when (cal.syllableBucket) {
                        1 -> R.string.detail_bucket_1
                        2 -> R.string.detail_bucket_2
                        3 -> R.string.detail_bucket_3
                        4 -> R.string.detail_bucket_4
                        else -> R.string.detail_bucket_all
                    }
                )
                val maeText = cal.holdoutMae?.let { String.format(Locale.US, "%.2f", it) } ?: "—"
                val baseText = cal.baselineMae?.let { String.format(Locale.US, "%.2f", it) } ?: "—"
                Text(
                    text = stringResource(
                        R.string.detail_calibration_row,
                        cal.sourceName,
                        bucketLabel,
                        cal.anchorCount,
                        maeText,
                        baseText,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    val skippedTitle = if (stats.alreadyPresent > 0) {
        stringResource(R.string.detail_skipped_title_existing, formatCount(stats.alreadyPresent))
    } else {
        stringResource(R.string.detail_skipped_title)
    }
    ExpandableSection(title = skippedTitle) {
        Text(
            text = stringResource(
                R.string.detail_skipped_summary,
                formatCount(stats.alreadyPresent),
                formatCount(stats.budgetSkipped),
                stats.unsupportedSyllables,
                stats.originalWordBasesAdjusted,
                stats.newWordsWithLmId,
                formatDuration(stats.elapsedMillis),
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (stats.unsupportedExamples.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            for (ex in stats.unsupportedExamples) {
                Text(
                    text = "${ex.sourceName}:${ex.line} · ${ex.word} (${ex.unsupported.joinToString(", ")})",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
internal fun OfflineLookupDialog(
    query: String,
    mode: LookupInputMode,
    supportsFlypy: Boolean,
    loading: Boolean,
    error: String?,
    results: List<StaticCandidate>,
    onQueryChange: (String) -> Unit,
    onModeChange: (LookupInputMode) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.lookup_title)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = mode == LookupInputMode.PINYIN,
                        onClick = { onModeChange(LookupInputMode.PINYIN) },
                        label = { Text(stringResource(R.string.lookup_mode_pinyin)) },
                    )
                    if (supportsFlypy) {
                        FilterChip(
                            selected = mode == LookupInputMode.FLYPY,
                            onClick = { onModeChange(LookupInputMode.FLYPY) },
                            label = { Text(stringResource(R.string.lookup_mode_flypy)) },
                        )
                    }
                }
                SettingsSearchField(
                    query = query,
                    onQueryChange = onQueryChange,
                    label = stringResource(
                        if (mode == LookupInputMode.PINYIN) R.string.lookup_hint_pinyin
                        else R.string.lookup_hint_flypy
                    ),
                )
                when {
                    loading -> Box(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.5.dp)
                    }
                    error != null -> Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    query.isNotBlank() && results.isEmpty() -> Text(
                        text = stringResource(R.string.lookup_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    results.isNotEmpty() -> LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 240.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(results) { item ->
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = item.word,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = stringResource(
                                        R.string.lookup_cost_format,
                                        item.totalCost,
                                        item.baseCost,
                                        item.edgeByte,
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        }
                    }
                }
                Text(
                    text = stringResource(R.string.lookup_disclaimer),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.dictionary_cancel))
            }
        },
    )
}

internal fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    return String.format(Locale.US, "%.2f MB", mb)
}

internal fun formatCount(value: Int): String = NumberFormat.getIntegerInstance(Locale.US).format(value)

internal fun formatDuration(millis: Long): String =
    String.format(Locale.US, "%.1f s", millis / 1000.0)
