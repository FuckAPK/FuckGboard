package org.lyaaz.fuckgboard.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.lyaaz.fuckgboard.BaselinePackInfo
import org.lyaaz.fuckgboard.DictionaryCommands
import org.lyaaz.fuckgboard.R
import org.lyaaz.fuckgboard.store.InstalledPatchMetadata
import org.lyaaz.ui.ActionPreferenceItem
import org.lyaaz.ui.PreferenceCategory
import org.lyaaz.ui.PreferenceGroup
import org.lyaaz.ui.SettingsList

@Composable
internal fun PatchDetailScreen(
    metadata: InstalledPatchMetadata,
    liveBaseline: BaselinePackInfo?,
    lookupAvailable: Boolean,
    onBack: () -> Unit,
    onOpenLookup: () -> Unit,
    onDelete: () -> Unit,
) {
    AppPageScaffold(
        title = stringResource(R.string.detail_title),
        onBack = onBack,
    ) {
        SettingsList {
            // 1. Live 4-file baseline dependency verification
            item(key = "deps") {
                PreferenceCategory(
                    title = stringResource(R.string.detail_baseline_deps, metadata.baselineDirectory),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for (depName in DictionaryCommands.BASELINE_REQUIRED_FILES) {
                            val expectedSha = metadata.baselineDependencies[depName]
                            val liveSha = liveBaseline?.files?.get(depName)?.sha256
                            val (label, tone) = when {
                                liveSha == null -> stringResource(R.string.detail_dep_unknown) to StatusTone.NEUTRAL
                                expectedSha == liveSha -> stringResource(R.string.detail_dep_match) to StatusTone.POSITIVE
                                else -> stringResource(R.string.detail_dep_mismatch) to StatusTone.WARNING
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = depName,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                                StatusBadge(text = label, tone = tone)
                            }
                        }
                    }
                }
            }

            // 2. Metrics
            item(key = "metrics") {
                BuildReportMetrics(metadata)
            }

            // 3. Participating sources
            item(key = "sources") {
                PreferenceCategory(title = stringResource(R.string.detail_sources_title)) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (src in metadata.sources) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = src.displayName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                                if (src.skippedReason != null) {
                                    StatusBadge(stringResource(R.string.badge_skipped), StatusTone.WARNING)
                                } else {
                                    Text(
                                        text = "${formatCount(src.eligibleRows)} 条",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 4. Calibration & filtering details
            item(key = "report_details") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    BuildReportDetails(metadata)
                }
            }

            // 5. Optional offline lookup
            item(key = "lookup") {
                PreferenceGroup {
                    ActionPreferenceItem(
                        title = stringResource(R.string.detail_lookup_title),
                        summary = stringResource(
                            if (lookupAvailable) R.string.detail_lookup_summary
                            else R.string.detail_lookup_unavailable
                        ),
                        enabled = lookupAvailable,
                        onClick = onOpenLookup,
                    )
                }
            }

            // 6. Danger zone delete
            item(key = "delete") {
                Spacer(Modifier.height(4.dp))
                OutlinedButton(
                    onClick = onDelete,
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.detail_delete_button))
                }
            }
        }
    }
}
