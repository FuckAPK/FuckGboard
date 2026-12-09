package org.lyaaz.fuckgboard.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.lyaaz.fuckgboard.DictionaryAccessMode
import org.lyaaz.fuckgboard.DictionaryOperation
import org.lyaaz.fuckgboard.DictionaryUiState
import org.lyaaz.fuckgboard.R
import org.lyaaz.ui.ActionPreferenceItem
import org.lyaaz.ui.PreferenceCategory
import org.lyaaz.ui.SettingsList

@Composable
internal fun SettingsScreen(
    state: DictionaryUiState,
    sourcesStorageBytes: Long,
    cacheStorageBytes: Long,
    onBack: () -> Unit,
    onAccessModeChange: (DictionaryAccessMode) -> Unit,
    onAuthorizeShizuku: () -> Unit,
    onRestartGboard: () -> Unit,
    onImportRawFiles: () -> Unit,
    onClearCache: () -> Unit,
) {
    val idle = state.operation == DictionaryOperation.IDLE

    AppPageScaffold(
        title = stringResource(R.string.settings_title),
        onBack = onBack,
    ) {
        SettingsList {
            // 1. Access & permissions
            item(key = "access") {
                PreferenceCategory(title = stringResource(R.string.settings_category_access)) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            DictionaryAccessMode.entries.forEach { mode ->
                                FilterChip(
                                    selected = state.accessMode == mode,
                                    enabled = idle,
                                    onClick = { onAccessModeChange(mode) },
                                    label = {
                                        Text(
                                            stringResource(
                                                when (mode) {
                                                    DictionaryAccessMode.DIRECT_ROOT -> R.string.dictionary_access_direct_root
                                                    DictionaryAccessMode.ROOT_SHIZUKU -> R.string.dictionary_access_root_shizuku
                                                }
                                            )
                                        )
                                    },
                                )
                            }
                        }
                        if (state.accessMode == DictionaryAccessMode.ROOT_SHIZUKU) {
                            Text(
                                text = stringResource(R.string.dictionary_access_shizuku_hint),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(onClick = onAuthorizeShizuku, enabled = idle) {
                                Text(stringResource(R.string.dictionary_shizuku_authorize))
                            }
                        }
                    }
                }
            }

            // 2. Gboard actions & path
            item(key = "gboard") {
                PreferenceCategory(title = stringResource(R.string.settings_category_gboard)) {
                    ActionPreferenceItem(
                        title = stringResource(R.string.action_restart_gboard),
                        summary = stringResource(R.string.settings_restart_summary),
                        enabled = idle,
                        onClick = onRestartGboard,
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.dictionary_target),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        SelectionContainer {
                            Text(
                                text = state.snapshot?.directory
                                    ?: stringResource(R.string.dictionary_target_pending),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // 3. Advanced & storage
            item(key = "advanced") {
                PreferenceCategory(title = stringResource(R.string.settings_category_advanced)) {
                    ActionPreferenceItem(
                        title = stringResource(R.string.dictionary_import_raw),
                        summary = stringResource(R.string.settings_import_raw_summary),
                        enabled = idle,
                        onClick = onImportRawFiles,
                    )
                    ActionPreferenceItem(
                        title = stringResource(R.string.settings_storage_title),
                        summary = stringResource(
                            R.string.settings_storage_summary,
                            formatBytes(sourcesStorageBytes),
                            formatBytes(cacheStorageBytes),
                        ),
                        enabled = idle,
                        onClick = onClearCache,
                    )
                }
            }
        }
    }
}
