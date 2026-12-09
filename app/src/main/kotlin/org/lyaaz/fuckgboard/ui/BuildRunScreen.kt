package org.lyaaz.fuckgboard.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.lyaaz.fuckgboard.BuildRunState
import org.lyaaz.fuckgboard.R
import org.lyaaz.ui.ActionPreferenceItem
import org.lyaaz.ui.PreferenceGroup
import org.lyaaz.ui.SettingsList
import org.lyaaz.ui.SettingsLoading

@Composable
internal fun BuildRunScreen(
    buildState: BuildRunState,
    onBack: () -> Unit,
    onCancelBuild: () -> Unit,
    onDiscardArtifact: () -> Unit,
    onInstallArtifact: () -> Unit,
    onOpenLookup: () -> Unit,
) {
    var confirmCancel by rememberSaveable { mutableStateOf(false) }

    val title = when (buildState) {
        is BuildRunState.Running, BuildRunState.Idle -> stringResource(R.string.run_title_building)
        is BuildRunState.Review -> stringResource(R.string.run_title_review)
        is BuildRunState.Failed -> stringResource(R.string.run_title_failed)
    }

    val handleBack = {
        when (buildState) {
            is BuildRunState.Running -> confirmCancel = true
            is BuildRunState.Review -> if (!buildState.installing) onBack()
            else -> onBack()
        }
    }

    AppPageScaffold(
        title = title,
        onBack = handleBack,
        bottomBar = {
            when (buildState) {
                is BuildRunState.Running -> {
                    Surface(tonalElevation = 3.dp, color = MaterialTheme.colorScheme.surfaceContainer) {
                        Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                            OutlinedButton(
                                onClick = { confirmCancel = true },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.run_cancel_build))
                            }
                        }
                    }
                }
                is BuildRunState.Failed -> {
                    Surface(tonalElevation = 3.dp, color = MaterialTheme.colorScheme.surfaceContainer) {
                        Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                            Button(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.run_back_to_studio))
                            }
                        }
                    }
                }
                is BuildRunState.Review -> {
                    Surface(tonalElevation = 3.dp, color = MaterialTheme.colorScheme.surfaceContainer) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            OutlinedButton(
                                onClick = onDiscardArtifact,
                                enabled = !buildState.installing,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.run_discard))
                            }
                            Button(
                                onClick = onInstallArtifact,
                                enabled = !buildState.installing,
                                modifier = Modifier.weight(1.4f),
                            ) {
                                Text(
                                    stringResource(
                                        if (buildState.installing) R.string.run_installing else R.string.run_install
                                    )
                                )
                            }
                        }
                    }
                }
                BuildRunState.Idle -> {}
            }
        },
    ) {
        SettingsList {
            when (buildState) {
                BuildRunState.Idle -> {
                    item(key = "idle") {
                        SettingsLoading(stringResource(R.string.run_title_building))
                    }
                }

                is BuildRunState.Running -> {
                    item(key = "stages") {
                        BuildStageList(
                            currentStage = buildState.currentStage,
                            completedStages = buildState.completedStages,
                            activeDetail = buildState.detail,
                        )
                    }
                }

                is BuildRunState.Failed -> {
                    item(key = "stages_failed") {
                        BuildStageList(
                            currentStage = null,
                            completedStages = buildState.completedStages,
                            failedStage = buildState.failedStage,
                        )
                    }
                    item(key = "error_card") {
                        PreferenceGroup {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.dictionary_error_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.error,
                                )
                                SelectionContainer {
                                    Text(
                                        text = buildState.message,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                }
                            }
                        }
                    }
                }

                is BuildRunState.Review -> {
                    val metadata = buildState.artifact.metadata
                    item(key = "review_banner") {
                        StatusHeroCard(
                            title = stringResource(R.string.run_review_banner),
                            description = "${metadata.baselineDirectory} · ${formatDuration(metadata.stats.elapsedMillis)}",
                            tone = StatusTone.POSITIVE,
                        )
                    }
                    if (buildState.installing) {
                        item(key = "installing") {
                            SettingsLoading(stringResource(R.string.run_installing))
                        }
                    }
                    item(key = "metrics") {
                        BuildReportMetrics(metadata)
                    }
                    item(key = "details") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            BuildReportDetails(metadata)
                        }
                    }
                    item(key = "lookup_action") {
                        PreferenceGroup {
                            ActionPreferenceItem(
                                title = stringResource(R.string.detail_lookup_title),
                                summary = stringResource(R.string.detail_lookup_summary),
                                enabled = !buildState.installing,
                                onClick = onOpenLookup,
                            )
                        }
                    }
                    item(key = "bottom_space") {
                        Spacer(Modifier.height(16.dp))
                    }
                }
            }
        }
    }

    if (confirmCancel) {
        AlertDialog(
            onDismissRequest = { confirmCancel = false },
            title = { Text(stringResource(R.string.run_cancel_confirm_title)) },
            text = { Text(stringResource(R.string.run_cancel_confirm_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmCancel = false
                        onCancelBuild()
                    },
                ) {
                    Text(stringResource(R.string.run_cancel_build), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmCancel = false }) {
                    Text(stringResource(R.string.dictionary_cancel))
                }
            },
        )
    }
}
