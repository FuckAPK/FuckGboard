package org.lyaaz.fuckgboard.compiler

import java.io.File
import org.lyaaz.fuckgboard.store.SourceFormat
import org.lyaaz.fuckgboard.store.SourceProfileSummary
import org.lyaaz.fuckgboard.store.SourceSkipReason

data class PreviewEntry(
    val text: String,
    val reading: String,
    val weight: Double?,
)

data class SourcePreviewResult(
    val entries: List<PreviewEntry>,
    val truncated: Boolean,
)

/** Unified format detection, profiling, and streaming entry reader across Rime, Sogou .scel, and plain text. */
object SourceAdapters {
    private class PreviewStopSignal : RuntimeException(null, null, false, false)

    /** Streams at most [limit] matching entries and stops early so huge dictionaries open in milliseconds. */
    fun previewEntries(
        file: File,
        format: SourceFormat,
        query: String = "",
        limit: Int = 200,
    ): SourcePreviewResult {
        val needle = query.trim().lowercase()
        val results = ArrayList<PreviewEntry>(minOf(limit, 256))
        var truncated = false
        try {
            forEachEntry(file, format) { entry ->
                val readingStr = entry.reading?.joinToString(" ").orEmpty()
                if (needle.isNotEmpty()) {
                    val matchesWord = entry.text.lowercase().contains(needle)
                    val matchesReading = readingStr.lowercase().contains(needle)
                    if (!matchesWord && !matchesReading) return@forEachEntry
                }
                if (results.size >= limit) {
                    truncated = true
                    throw PreviewStopSignal()
                }
                results.add(PreviewEntry(entry.text, readingStr, entry.weight))
            }
        } catch (_: PreviewStopSignal) {
            // Early exit once preview page is full.
        }
        return SourcePreviewResult(results, truncated)
    }
    fun detectFormat(file: File, displayName: String = file.name): SourceFormat {
        if (ScelParser.isScel(file)) return SourceFormat.SOGOU_SCEL
        val lower = displayName.lowercase()
        if (lower.endsWith(".scel")) return SourceFormat.SOGOU_SCEL
        if (lower.endsWith(".dict.yaml") || lower.endsWith(".yaml") || lower.endsWith(".yml")) {
            return SourceFormat.RIME_YAML
        }
        // Sniff the first few non-empty/non-comment lines for a YAML "---" header.
        val hasYamlHeader = runCatching {
            file.bufferedReader(Charsets.UTF_8).use { reader ->
                var seen = 0
                while (seen < 40) {
                    val raw = reader.readLine() ?: break
                    val line = (if (seen == 0) raw.removePrefix("\uFEFF") else raw).trim()
                    seen++
                    if (line.isEmpty() || line.startsWith('#')) continue
                    return@use line == "---"
                }
                false
            }
        }.getOrDefault(false)
        return if (hasYamlHeader) SourceFormat.RIME_YAML else SourceFormat.PLAIN_TEXT
    }

    fun profile(file: File, displayName: String = file.name): SourceProfileSummary {
        val format = detectFormat(file, displayName)
        return try {
            when (format) {
                SourceFormat.RIME_YAML -> profileRime(file)
                SourceFormat.SOGOU_SCEL -> profileScel(file)
                SourceFormat.PLAIN_TEXT -> profilePlainText(file)
            }
        } catch (error: Exception) {
            SourceProfileSummary(
                entries = 0,
                validWeights = 0,
                readingPresent = 0,
                readingMissing = 0,
                distinctWeights = 0,
                constantWeights = false,
                skipReason = SourceSkipReason.SCHEMA_ERROR,
                schemaError = error.message ?: "无法解析词库文件",
                format = format,
            )
        }
    }

    fun forEachEntry(file: File, format: SourceFormat, onEntry: (RimeEntry) -> Unit) {
        when (format) {
            SourceFormat.RIME_YAML -> RimeParser.forEachEntry(file, strictHeader = false) { entry ->
                val normalizedReading = entry.reading
                    ?.flatMap { PinyinNormalizer.splitAndNormalize(it) }
                    ?.takeIf { it.isNotEmpty() }
                onEntry(entry.copy(reading = normalizedReading))
            }
            SourceFormat.SOGOU_SCEL -> ScelParser.forEachEntry(file) { scel ->
                val reading = scel.reading
                    .flatMap { PinyinNormalizer.splitAndNormalize(it) }
                    .takeIf { it.isNotEmpty() }
                val weight = scel.weight
                val status = if (weight != null && weight.isFinite() && weight > 0) {
                    WeightStatus.VALID
                } else {
                    WeightStatus.MISSING
                }
                onEntry(
                    RimeEntry(
                        text = scel.text,
                        reading = reading,
                        weight = weight.takeIf { status == WeightStatus.VALID },
                        line = scel.index + 1,
                        weightStatus = status,
                        rawWeight = weight?.toString(),
                        rawCode = reading?.joinToString(" "),
                    )
                )
            }
            SourceFormat.PLAIN_TEXT -> PlainTextDictParser.forEachEntry(file, onEntry)
        }
    }

    private fun profileRime(file: File): SourceProfileSummary {
        val prof = RimeParser.profile(file, strictHeader = false)
        if (prof.entries == 0 && prof.schema.hasImportTables) {
            return SourceProfileSummary(
                entries = 0,
                validWeights = 0,
                readingPresent = 0,
                readingMissing = 0,
                distinctWeights = 0,
                constantWeights = false,
                skipReason = SourceSkipReason.SCHEMA_ERROR,
                schemaError = "此文件是 Rime 词库索引表（含 import_tables），请导入具体子词库文件",
                format = SourceFormat.RIME_YAML,
                metaTitle = prof.schema.metadata["name"],
            )
        }
        val validWeights = prof.weightStatusCounts[WeightStatus.VALID] ?: 0
        val skipReason = when {
            prof.readingPresent == 0 -> SourceSkipReason.NO_READING
            validWeights == 0 -> SourceSkipReason.NO_VALID_WEIGHTS
            prof.constantWeights -> SourceSkipReason.CONSTANT_WEIGHTS
            validWeights < DictionaryPipeline.MIN_ANCHORS -> SourceSkipReason.TOO_FEW_ENTRIES
            else -> null
        }
        return SourceProfileSummary(
            entries = prof.entries,
            validWeights = validWeights,
            readingPresent = prof.readingPresent,
            readingMissing = prof.readingMissing,
            distinctWeights = prof.distinctWeights,
            constantWeights = prof.constantWeights,
            constantWeightValue = if (prof.constantWeights) prof.minWeight else null,
            malformedLines = prof.malformedLines,
            skipReason = skipReason,
            schemaError = null,
            format = SourceFormat.RIME_YAML,
            metaTitle = prof.schema.metadata["name"],
        )
    }

    private fun profileScel(file: File): SourceProfileSummary {
        val prof = ScelParser.profile(file)
        val isSequentialIndex = prof.validWeights >= 2 &&
            prof.distinctWeights == prof.validWeights &&
            prof.minWeight == 1.0 &&
            prof.maxWeight == prof.validWeights.toDouble()
        val skipReason = when {
            prof.readingPresent == 0 -> SourceSkipReason.NO_READING
            prof.validWeights == 0 -> SourceSkipReason.NO_VALID_WEIGHTS
            prof.constantWeights -> SourceSkipReason.CONSTANT_WEIGHTS
            isSequentialIndex -> SourceSkipReason.SEQUENTIAL_WEIGHTS
            prof.validWeights < DictionaryPipeline.MIN_ANCHORS -> SourceSkipReason.TOO_FEW_ENTRIES
            else -> null
        }
        val title = listOfNotNull(
            prof.header.title.takeIf { it.isNotBlank() },
            prof.header.category.takeIf { it.isNotBlank() },
        ).joinToString(" · ").takeIf { it.isNotBlank() }
        return SourceProfileSummary(
            entries = prof.entries,
            validWeights = prof.validWeights,
            readingPresent = prof.readingPresent,
            readingMissing = prof.entries - prof.readingPresent,
            distinctWeights = prof.distinctWeights,
            constantWeights = prof.constantWeights,
            constantWeightValue = if (prof.constantWeights) prof.minWeight else null,
            malformedLines = 0,
            skipReason = skipReason,
            schemaError = null,
            format = SourceFormat.SOGOU_SCEL,
            metaTitle = title,
        )
    }

    private fun profilePlainText(file: File): SourceProfileSummary {
        val prof = PlainTextDictParser.profile(file)
        if (prof.entries == 0) {
            return SourceProfileSummary(
                entries = 0,
                validWeights = 0,
                readingPresent = 0,
                readingMissing = 0,
                distinctWeights = 0,
                constantWeights = false,
                malformedLines = prof.malformedLines,
                skipReason = SourceSkipReason.SCHEMA_ERROR,
                schemaError = "未识别到有效词条（支持“词<Tab>拼音[权重]”、Fcitx5 或搜狗导出文本格式）",
                format = SourceFormat.PLAIN_TEXT,
            )
        }
        val skipReason = when {
            prof.readingPresent == 0 -> SourceSkipReason.NO_READING
            prof.validWeights == 0 -> SourceSkipReason.NO_VALID_WEIGHTS
            prof.constantWeights -> SourceSkipReason.CONSTANT_WEIGHTS
            prof.validWeights < DictionaryPipeline.MIN_ANCHORS -> SourceSkipReason.TOO_FEW_ENTRIES
            else -> null
        }
        return SourceProfileSummary(
            entries = prof.entries,
            validWeights = prof.validWeights,
            readingPresent = prof.readingPresent,
            readingMissing = prof.readingMissing,
            distinctWeights = prof.distinctWeights,
            constantWeights = prof.constantWeights,
            constantWeightValue = if (prof.constantWeights) prof.minWeight else null,
            malformedLines = prof.malformedLines,
            skipReason = skipReason,
            schemaError = null,
            format = SourceFormat.PLAIN_TEXT,
        )
    }
}
