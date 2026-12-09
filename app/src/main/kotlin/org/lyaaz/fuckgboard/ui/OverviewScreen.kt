package org.lyaaz.fuckgboard.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.lyaaz.fuckgboard.BaselineDrift
import org.lyaaz.fuckgboard.DictionaryAccessMode
import org.lyaaz.fuckgboard.DictionaryOperation
import org.lyaaz.fuckgboard.DictionaryUiState
import org.lyaaz.fuckgboard.R
import org.lyaaz.fuckgboard.compiler.BuildEngine
import org.lyaaz.fuckgboard.store.InstalledPatchMetadata
import org.lyaaz.ui.PreferenceGroup
import org.lyaaz.ui.SettingsList
import org.lyaaz.ui.SettingsLoading
import org.lyaaz.ui.SettingsMessage

@Composable
internal fun OverviewScreen(
    state: DictionaryUiState,
    onRefresh: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenBuildStudio: () -> Unit,
    onOpenPatchDetail: (String) -> Unit,
    onSelectLanguage: (String) -> Unit,
    onImportRawFiles: () -> Unit,
    onAuthorizeShizuku: () -> Unit,
    onRestartGboard: () -> Unit,
    onDelete: (String) -> Unit,
    onCancelDelete: () -> Unit,
    onConfirmDelete: () -> Unit,
) {
    val idle = state.operation == DictionaryOperation.IDLE
    val isZhCn = state.language == "zh_CN"
    val baseline = state.baselines[state.language]
    val mainMetadata = state.installedMetadata[BuildEngine.MAIN_DICTIONARY_RESOURCE]
    val files = state.snapshot?.files.orEmpty()
    val hasMainInstalled = files.any { it.name == BuildEngine.MAIN_DICTIONARY_RESOURCE }
    val drift = state.mainBaselineDrift

    var menuExpanded by remember { mutableStateOf(false) }
    var showLanguageDialog by rememberSaveable { mutableStateOf(false) }
    var customLanguageInput by rememberSaveable { mutableStateOf(state.language) }

    val locale = Locale.getDefault()
    val timeZone = TimeZone.getDefault()
    val dateFormat = remember(locale, timeZone.id) {
        SimpleDateFormat("yyyy-MM-dd HH:mm", locale).apply { this.timeZone = timeZone }
    }

    AppPageScaffold(
        title = stringResource(R.string.dictionary_title),
        actions = {
            IconButton(onClick = onRefresh, enabled = idle) {
                Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.dictionary_refresh))
            }
            IconButton(onClick = onOpenSettings, enabled = idle) {
                Icon(Icons.Default.Settings, contentDescription = stringResource(R.string.nav_settings))
            }
            Box {
                IconButton(onClick = { menuExpanded = true }, enabled = idle) {
                    Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.nav_more))
                }
                DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.dictionary_import_raw)) },
                        onClick = {
                            menuExpanded = false
                            onImportRawFiles()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_restart_gboard)) },
                        onClick = {
                            menuExpanded = false
                            onRestartGboard()
                        },
                    )
                }
            }
        },
        floatingActionButton = {
            if (state.snapshot != null) {
                if (isZhCn) {
                    ExtendedFloatingActionButton(
                        onClick = { if (idle) onOpenBuildStudio() },
                        icon = { Icon(Icons.Default.Build, contentDescription = null) },
                        text = { Text(stringResource(R.string.action_build_rime)) },
                    )
                } else {
                    ExtendedFloatingActionButton(
                        onClick = { if (idle) onImportRawFiles() },
                        icon = { Icon(Icons.Default.Add, contentDescription = null) },
                        text = { Text(stringResource(R.string.dictionary_import)) },
                    )
                }
            }
        },
    ) {
        SettingsList {
            // 1. Status Hero Card (6 clear states)
            item(key = "hero") {
                val unauthorized = state.snapshot == null && state.error != null && idle
                when {
                    unauthorized -> {
                        StatusHeroCard(
                            title = stringResource(R.string.status_unauthorized_title),
                            description = state.error,
                            tone = StatusTone.ERROR,
                        ) {
                            if (state.accessMode == DictionaryAccessMode.ROOT_SHIZUKU) {
                                TextButton(onClick = onOpenSettings, enabled = idle) {
                                    Text(stringResource(R.string.action_open_settings))
                                }
                                Button(onClick = onAuthorizeShizuku, enabled = idle) {
                                    Text(stringResource(R.string.dictionary_shizuku_authorize))
                                }
                            } else {
                                Button(onClick = onOpenSettings, enabled = idle) {
                                    Text(stringResource(R.string.action_open_settings))
                                }
                            }
                        }
                    }

                    isZhCn && hasMainInstalled && drift is BaselineDrift.Drifted -> {
                        StatusHeroCard(
                            title = stringResource(R.string.status_drift_title),
                            description = stringResource(
                                R.string.status_drift_desc,
                                drift.currentPackDir,
                                drift.builtPackDir,
                            ),
                            tone = StatusTone.WARNING,
                        ) {
                            TextButton(
                                onClick = { onDelete(BuildEngine.MAIN_DICTIONARY_RESOURCE) },
                                enabled = idle,
                            ) {
                                Text(stringResource(R.string.action_remove_overlay))
                            }
                            Button(onClick = onOpenBuildStudio, enabled = idle) {
                                Text(stringResource(R.string.action_rebuild_for_new_baseline))
                            }
                        }
                    }

                    isZhCn && hasMainInstalled && mainMetadata != null -> {
                        StatusHeroCard(
                            title = stringResource(R.string.status_active_title),
                            description = stringResource(
                                R.string.status_active_desc,
                                baseline?.packDir ?: mainMetadata.baselineDirectory,
                            ),
                            tone = StatusTone.POSITIVE,
                        ) {
                            TextButton(onClick = onOpenBuildStudio, enabled = idle) {
                                Text(stringResource(R.string.action_rebuild_rime))
                            }
                            FilledTonalButton(onClick = onRestartGboard, enabled = idle) {
                                Text(stringResource(R.string.action_restart_gboard))
                            }
                        }
                    }

                    files.isNotEmpty() -> {
                        StatusHeroCard(
                            title = stringResource(R.string.status_manual_active_title),
                            description = stringResource(R.string.status_manual_active_desc, files.size),
                            tone = StatusTone.POSITIVE,
                        ) {
                            FilledTonalButton(onClick = onRestartGboard, enabled = idle) {
                                Text(stringResource(R.string.action_restart_gboard))
                            }
                        }
                    }

                    baseline != null -> {
                        StatusHeroCard(
                            title = stringResource(R.string.status_ready_title),
                            description = stringResource(R.string.status_ready_desc, baseline.packDir),
                            tone = StatusTone.NEUTRAL,
                        ) {
                            if (isZhCn) {
                                Button(onClick = onOpenBuildStudio, enabled = idle) {
                                    Text(stringResource(R.string.action_build_rime))
                                }
                            } else {
                                Button(onClick = onImportRawFiles, enabled = idle) {
                                    Text(stringResource(R.string.dictionary_import))
                                }
                            }
                        }
                    }

                    state.snapshot != null -> {
                        StatusHeroCard(
                            title = stringResource(R.string.status_no_baseline_title, state.language),
                            description = stringResource(R.string.status_no_baseline_desc),
                            tone = StatusTone.NEUTRAL,
                        ) {
                            TextButton(onClick = onImportRawFiles, enabled = idle) {
                                Text(stringResource(R.string.dictionary_import_raw))
                            }
                        }
                    }
                }
            }

            // Explicit pending-restart action banner after mutations
            if (state.needsRestart && state.snapshot != null) {
                item(key = "restart_banner") {
                    PreferenceGroup(highlighted = true) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.needs_restart_banner),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = onRestartGboard, enabled = idle) {
                                Text(stringResource(R.string.action_restart_gboard))
                            }
                        }
                    }
                }
            }

            // 2. Discovered languages chip strip + manual fallback
            item(key = "languages") {
                val chips = remember(state.discoveredLanguages, state.language) {
                    buildList {
                        addAll(state.discoveredLanguages)
                        if (state.language !in this) add(state.language)
                        if (isEmpty()) add("zh_CN")
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    for (lang in chips) {
                        FilterChip(
                            selected = state.language == lang,
                            enabled = idle,
                            onClick = { onSelectLanguage(lang) },
                            label = { Text(lang) },
                        )
                    }
                    FilterChip(
                        selected = false,
                        enabled = idle,
                        onClick = {
                            customLanguageInput = state.language
                            showLanguageDialog = true
                        },
                        label = { Text(stringResource(R.string.language_other_chip)) },
                    )
                }
            }

            if (!isZhCn && state.snapshot != null) {
                item(key = "non_zh_hint") {
                    SettingsMessage(
                        title = state.language,
                        description = stringResource(R.string.status_non_zh_hint),
                    )
                }
            }

            // Non-blocking error details (when snapshot already loaded)
            if (state.error != null && state.snapshot != null) {
                item(key = "error") {
                    PreferenceGroup {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                stringResource(R.string.dictionary_error_title),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                            SelectionContainer {
                                Text(state.error, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }

            // 3. Installed Overlays Header
            item(key = "installed_header") {
                Text(
                    stringResource(R.string.dictionary_installed),
                    modifier = Modifier.padding(start = 4.dp, top = 8.dp, bottom = 2.dp),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            val progressRes = when (state.operation) {
                DictionaryOperation.REFRESHING -> R.string.dictionary_loading
                DictionaryOperation.PICKING -> R.string.dictionary_picking
                DictionaryOperation.IMPORTING -> R.string.dictionary_importing
                DictionaryOperation.DELETING -> R.string.dictionary_deleting
                DictionaryOperation.AUTHORIZING -> R.string.dictionary_shizuku_authorizing
                DictionaryOperation.RESTARTING -> R.string.gboard_restarting
                else -> null
            }
            if (progressRes != null) {
                item(key = "progress") {
                    SettingsLoading(stringResource(progressRes))
                }
            }

            if (files.isEmpty() && state.snapshot != null && progressRes == null) {
                item(key = "empty") {
                    Text(
                        stringResource(R.string.dictionary_empty),
                        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            items(files, key = { "file:${it.name}" }) { file ->
                val modified = remember(file.modifiedMillis, dateFormat) {
                    dateFormat.format(Date(file.modifiedMillis))
                }
                val meta = state.installedMetadata[file.name]
                val fileDrift = if (file.name == BuildEngine.MAIN_DICTIONARY_RESOURCE && isZhCn) drift else null
                InstalledPatchCard(
                    fileName = file.name,
                    modifiedText = modified,
                    metadata = meta,
                    drift = fileDrift,
                    enabled = idle,
                    onClick = { if (meta != null) onOpenPatchDetail(file.name) },
                    onDelete = { onDelete(file.name) },
                )
            }

            // Extra bottom spacing so ExtendedFAB never covers the last card
            item(key = "fab_spacer") {
                Spacer(Modifier.height(72.dp))
            }
        }
    }

    if (showLanguageDialog) {
        AlertDialog(
            onDismissRequest = { showLanguageDialog = false },
            title = { Text(stringResource(R.string.language_dialog_title)) },
            text = {
                OutlinedTextField(
                    value = customLanguageInput,
                    onValueChange = { customLanguageInput = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.dictionary_language)) },
                    supportingText = { Text(stringResource(R.string.dictionary_language_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val trimmed = customLanguageInput.trim()
                        if (trimmed.isNotEmpty()) {
                            showLanguageDialog = false
                            onSelectLanguage(trimmed)
                        }
                    },
                    enabled = customLanguageInput.isNotBlank(),
                ) {
                    Text(stringResource(R.string.dictionary_apply_language))
                }
            },
            dismissButton = {
                TextButton(onClick = { showLanguageDialog = false }) {
                    Text(stringResource(R.string.dictionary_cancel))
                }
            },
        )
    }

    if (state.operation == DictionaryOperation.CONFIRMING_DELETE && state.pendingDelete != null) {
        AlertDialog(
            onDismissRequest = onCancelDelete,
            title = { Text(stringResource(R.string.dictionary_delete_title)) },
            text = { Text(stringResource(R.string.dictionary_delete_message, state.pendingDelete)) },
            confirmButton = {
                TextButton(onClick = onConfirmDelete) {
                    Text(stringResource(R.string.dictionary_delete_confirm), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = onCancelDelete) { Text(stringResource(R.string.dictionary_cancel)) }
            },
        )
    }
}

@Composable
private fun InstalledPatchCard(
    fileName: String,
    modifiedText: String,
    metadata: InstalledPatchMetadata?,
    drift: BaselineDrift?,
    enabled: Boolean,
    onClick: () -> Unit,
    onDelete: () -> Unit,
) {
    PreferenceGroup {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (metadata != null) Modifier.clickable(enabled = enabled, onClick = onClick) else Modifier)
                .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = fileName,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    when {
                        metadata == null -> StatusBadge(
                            stringResource(R.string.badge_manual),
                            StatusTone.NEUTRAL,
                        )
                        drift is BaselineDrift.Drifted -> StatusBadge(
                            stringResource(R.string.badge_drifted),
                            StatusTone.WARNING,
                        )
                        drift is BaselineDrift.Matched -> StatusBadge(
                            stringResource(R.string.badge_matched),
                            StatusTone.POSITIVE,
                        )
                    }
                }
                if (metadata != null) {
                    val activeNames = metadata.sources
                        .filter { it.skippedReason == null }
                        .joinToString(" + ") { it.displayName.removeSuffix(".dict.yaml") }
                        .ifEmpty { "Rime" }
                    Text(
                        text = stringResource(
                            R.string.patch_summary_counts,
                            activeNames,
                            formatCount(metadata.stats.newWords),
                            formatCount(metadata.stats.existingWordNewReadings),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val deltaText = if (metadata.originalBytes > 0) {
                        val pct = (metadata.outputBytes - metadata.originalBytes) * 100.0 / metadata.originalBytes
                        String.format(Locale.US, "%+.1f%%", pct)
                    } else "—"
                    Text(
                        text = stringResource(
                            R.string.patch_summary_size,
                            formatBytes(metadata.outputBytes),
                            deltaText,
                            modifiedText,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(
                        text = stringResource(R.string.patch_manual_subtitle, modifiedText),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            IconButton(onClick = onDelete, enabled = enabled) {
                Icon(
                    Icons.Default.Delete,
                    contentDescription = stringResource(R.string.dictionary_delete_action, fileName),
                )
            }
        }
    }
}
