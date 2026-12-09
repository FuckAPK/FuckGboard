package org.lyaaz.fuckgboard.store

import java.io.File

data class BuiltSourceSummary(
    val displayName: String,
    val sha256: String,
    val eligibleRows: Int,
    val skippedReason: String? = null,
)

data class CalibrationSummary(
    val sourceName: String,
    val syllableBucket: Int, // 0 = all, 1/2/3/4 = 1/2/3/4+
    val anchorCount: Int,
    val intercept: Double,
    val slope: Double,
    val holdoutMae: Double?,
    val baselineMae: Double?,
)

data class UnsupportedSyllableExample(
    val sourceName: String,
    val line: Int,
    val word: String,
    val unsupported: List<String>,
)

data class BuildStatsSummary(
    val originalWords: Int,
    val newWords: Int,
    val newWordReadings: Int,
    val existingWordNewReadings: Int,
    val totalKeys: Int,
    val totalEdges: Int,
    val originalEdges: Int,
    val budgetSkipped: Int,
    val unsupportedSyllables: Int,
    val unsupportedExamples: List<UnsupportedSyllableExample>,
    val originalWordBasesAdjusted: Int,
    val newWordsWithLmId: Int,
    val elapsedMillis: Long,
    val alreadyPresent: Int = 0,
)

data class InstalledPatchMetadata(
    val language: String,
    val resourceName: String,
    val installedAtMillis: Long,
    val outputSha256: String,
    val outputBytes: Long,
    val originalBytes: Long,
    val baselineDirectory: String,
    val baselineDependencies: Map<String, String>,
    val sources: List<BuiltSourceSummary>,
    val policy: BuildPolicy,
    val stats: BuildStatsSummary,
    val calibrations: List<CalibrationSummary>,
)

/** Stores patch build metadata in FuckGboard's private directory without touching Gboard's data dir. */
class PatchMetadataStore(private val rootDir: File) {
    private val installedDir = File(rootDir, "installed")

    private fun fileFor(language: String, resourceName: String): File =
        File(File(installedDir, language), "$resourceName.json")

    fun load(language: String, resourceName: String): InstalledPatchMetadata? {
        val file = fileFor(language, resourceName)
        if (!file.isFile) return null
        return runCatching {
            decode(SimpleJson.parseObject(file.readText(Charsets.UTF_8)))
        }.getOrNull()
    }

    fun loadAllForLanguage(language: String): Map<String, InstalledPatchMetadata> {
        val dir = File(installedDir, language)
        if (!dir.isDirectory) return emptyMap()
        val result = LinkedHashMap<String, InstalledPatchMetadata>()
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(".json")) {
                val parsed = runCatching {
                    decode(SimpleJson.parseObject(file.readText(Charsets.UTF_8)))
                }.getOrNull()
                if (parsed != null) {
                    result[parsed.resourceName] = parsed
                }
            }
        }
        return result
    }

    fun save(metadata: InstalledPatchMetadata) {
        val file = fileFor(metadata.language, metadata.resourceName)
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(SimpleJson.encode(encode(metadata)), Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
            tmp.delete()
        }
    }

    fun delete(language: String, resourceName: String) {
        fileFor(language, resourceName).delete()
    }

    private fun encode(m: InstalledPatchMetadata): Map<String, Any?> = mapOf(
        "schema_version" to 1,
        "language" to m.language,
        "resource_name" to m.resourceName,
        "installed_at_millis" to m.installedAtMillis,
        "output_sha256" to m.outputSha256,
        "output_bytes" to m.outputBytes,
        "original_bytes" to m.originalBytes,
        "baseline_directory" to m.baselineDirectory,
        "baseline_dependencies" to m.baselineDependencies,
        "policy" to mapOf(
            "max_new_words" to m.policy.maxNewWords,
            "min_weight" to m.policy.minWeight,
        ),
        "sources" to m.sources.map { s ->
            mapOf(
                "display_name" to s.displayName,
                "sha256" to s.sha256,
                "eligible_rows" to s.eligibleRows,
                "skipped_reason" to s.skippedReason,
            )
        },
        "stats" to mapOf(
            "original_words" to m.stats.originalWords,
            "new_words" to m.stats.newWords,
            "new_word_readings" to m.stats.newWordReadings,
            "existing_word_new_readings" to m.stats.existingWordNewReadings,
            "total_keys" to m.stats.totalKeys,
            "total_edges" to m.stats.totalEdges,
            "original_edges" to m.stats.originalEdges,
            "budget_skipped" to m.stats.budgetSkipped,
            "unsupported_syllables" to m.stats.unsupportedSyllables,
            "unsupported_examples" to m.stats.unsupportedExamples.map { ex ->
                mapOf(
                    "source_name" to ex.sourceName,
                    "line" to ex.line,
                    "word" to ex.word,
                    "unsupported" to ex.unsupported,
                )
            },
            "original_word_bases_adjusted" to m.stats.originalWordBasesAdjusted,
            "new_words_with_lm_id" to m.stats.newWordsWithLmId,
            "elapsed_millis" to m.stats.elapsedMillis,
            "already_present" to m.stats.alreadyPresent,
        ),
        "calibrations" to m.calibrations.map { c ->
            mapOf(
                "source_name" to c.sourceName,
                "syllable_bucket" to c.syllableBucket,
                "anchor_count" to c.anchorCount,
                "intercept" to c.intercept,
                "slope" to c.slope,
                "holdout_mae" to c.holdoutMae,
                "baseline_mae" to c.baselineMae,
            )
        },
    )

    @Suppress("UNCHECKED_CAST")
    private fun decode(map: Map<String, Any?>): InstalledPatchMetadata {
        val deps = (map["baseline_dependencies"] as? Map<String, Any?>)
            ?.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }
            ?.toMap()
            .orEmpty()
        val policyMap = map["policy"] as? Map<String, Any?>
        val policy = BuildPolicy(
            maxNewWords = (policyMap?.get("max_new_words") as? Number)?.toInt()
                ?: BuildPolicy.DEFAULT_MAX_NEW_WORDS,
            minWeight = (policyMap?.get("min_weight") as? Number)?.toDouble() ?: 0.0,
        )
        val sources = (map["sources"] as? List<*>)?.mapNotNull { item ->
            val obj = item as? Map<String, Any?> ?: return@mapNotNull null
            BuiltSourceSummary(
                displayName = obj["display_name"] as? String ?: return@mapNotNull null,
                sha256 = obj["sha256"] as? String ?: "",
                eligibleRows = (obj["eligible_rows"] as? Number)?.toInt() ?: 0,
                skippedReason = obj["skipped_reason"] as? String,
            )
        }.orEmpty()
        val statsMap = map["stats"] as? Map<String, Any?> ?: emptyMap()
        val examples = (statsMap["unsupported_examples"] as? List<*>)?.mapNotNull { item ->
            val obj = item as? Map<String, Any?> ?: return@mapNotNull null
            UnsupportedSyllableExample(
                sourceName = obj["source_name"] as? String ?: "",
                line = (obj["line"] as? Number)?.toInt() ?: 0,
                word = obj["word"] as? String ?: "",
                unsupported = (obj["unsupported"] as? List<*>)?.mapNotNull { it as? String }.orEmpty(),
            )
        }.orEmpty()
        val stats = BuildStatsSummary(
            originalWords = (statsMap["original_words"] as? Number)?.toInt() ?: 0,
            newWords = (statsMap["new_words"] as? Number)?.toInt() ?: 0,
            newWordReadings = (statsMap["new_word_readings"] as? Number)?.toInt() ?: 0,
            existingWordNewReadings = (statsMap["existing_word_new_readings"] as? Number)?.toInt() ?: 0,
            totalKeys = (statsMap["total_keys"] as? Number)?.toInt() ?: 0,
            totalEdges = (statsMap["total_edges"] as? Number)?.toInt() ?: 0,
            originalEdges = (statsMap["original_edges"] as? Number)?.toInt() ?: 0,
            budgetSkipped = (statsMap["budget_skipped"] as? Number)?.toInt() ?: 0,
            unsupportedSyllables = (statsMap["unsupported_syllables"] as? Number)?.toInt() ?: 0,
            unsupportedExamples = examples,
            originalWordBasesAdjusted = (statsMap["original_word_bases_adjusted"] as? Number)?.toInt() ?: 0,
            newWordsWithLmId = (statsMap["new_words_with_lm_id"] as? Number)?.toInt() ?: 0,
            elapsedMillis = (statsMap["elapsed_millis"] as? Number)?.toLong() ?: 0L,
            alreadyPresent = (statsMap["already_present"] as? Number)?.toInt() ?: 0,
        )
        val calibrations = (map["calibrations"] as? List<*>)?.mapNotNull { item ->
            val obj = item as? Map<String, Any?> ?: return@mapNotNull null
            CalibrationSummary(
                sourceName = obj["source_name"] as? String ?: return@mapNotNull null,
                syllableBucket = (obj["syllable_bucket"] as? Number)?.toInt() ?: 0,
                anchorCount = (obj["anchor_count"] as? Number)?.toInt() ?: 0,
                intercept = (obj["intercept"] as? Number)?.toDouble() ?: 0.0,
                slope = (obj["slope"] as? Number)?.toDouble() ?: 0.0,
                holdoutMae = (obj["holdout_mae"] as? Number)?.toDouble(),
                baselineMae = (obj["baseline_mae"] as? Number)?.toDouble(),
            )
        }.orEmpty()
        return InstalledPatchMetadata(
            language = map["language"] as String,
            resourceName = map["resource_name"] as String,
            installedAtMillis = (map["installed_at_millis"] as Number).toLong(),
            outputSha256 = map["output_sha256"] as String,
            outputBytes = (map["output_bytes"] as Number).toLong(),
            originalBytes = (map["original_bytes"] as Number).toLong(),
            baselineDirectory = map["baseline_directory"] as String,
            baselineDependencies = deps,
            sources = sources,
            policy = policy,
            stats = stats,
            calibrations = calibrations,
        )
    }
}
