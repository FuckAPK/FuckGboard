package org.lyaaz.fuckgboard.store

import java.io.File
import java.util.UUID

enum class SourceFormat {
    RIME_YAML,
    SOGOU_SCEL,
    PLAIN_TEXT,
}

enum class FixedCostTier(val targetCost: Int) {
    LOW_SUPPLEMENT(240),
    MEDIUM_NORMAL(200),
    HIGH_PERSONAL(155),
}

enum class SourceSkipReason {
    CONSTANT_WEIGHTS,
    SEQUENTIAL_WEIGHTS,
    TOO_FEW_ENTRIES,
    NO_READING,
    NO_VALID_WEIGHTS,
    SCHEMA_ERROR,
}

data class SourceProfileSummary(
    val entries: Int,
    val validWeights: Int,
    val readingPresent: Int,
    val readingMissing: Int,
    val distinctWeights: Int,
    val constantWeights: Boolean,
    val constantWeightValue: Double? = null,
    val malformedLines: Int = 0,
    val skipReason: SourceSkipReason? = null,
    val schemaError: String? = null,
    val format: SourceFormat = SourceFormat.RIME_YAML,
    val metaTitle: String? = null,
) {
    val usable: Boolean get() = skipReason == null

    /** Any source with pinyin readings (even without variable weights) can opt into a fixed-priority tier. */
    val supportsFixedCost: Boolean
        get() = readingPresent > 0 && skipReason != SourceSkipReason.SCHEMA_ERROR && skipReason != SourceSkipReason.NO_READING
}

data class RecipeSource(
    val id: String,
    val displayName: String,
    val fileName: String,
    val sha256: String,
    val sizeBytes: Long,
    val enabled: Boolean,
    val addedAtMillis: Long,
    val profile: SourceProfileSummary,
    val format: SourceFormat = profile.format,
    val fixedCostTier: FixedCostTier? = null,
) {
    val activeForBuild: Boolean
        get() = enabled && (profile.usable || (profile.supportsFixedCost && fixedCostTier != null))
}

data class BuildPolicy(
    val maxNewWords: Int = DEFAULT_MAX_NEW_WORDS,
    val minWeight: Double = 0.0,
) {
    companion object {
        const val DEFAULT_MAX_NEW_WORDS = 100_000
    }
}

data class BuildRecipe(
    val sources: List<RecipeSource> = emptyList(),
    val policy: BuildPolicy = BuildPolicy(),
) {
    val activeSources: List<RecipeSource> get() = sources.filter { it.activeForBuild }
}

/** Persists the single zh_CN Rime build recipe and imported source files in app-private storage. */
class RecipeStore(private val rootDir: File) {
    private val recipeFile = File(rootDir, "recipe.json")
    private val sourcesDir = File(rootDir, "sources")
    private val workDir = File(rootDir, "work")

    fun sourceFile(source: RecipeSource): File = File(sourcesDir, source.fileName)

    fun workDirectory(): File = workDir.apply { mkdirs() }

    fun load(): BuildRecipe {
        if (!recipeFile.isFile) return BuildRecipe()
        return runCatching {
            val map = SimpleJson.parseObject(recipeFile.readText(Charsets.UTF_8))
            decodeRecipe(map).let { recipe ->
                // Drop orphaned entries whose backing file vanished.
                recipe.copy(sources = recipe.sources.filter { sourceFile(it).isFile })
            }
        }.getOrElse { BuildRecipe() }
    }

    fun save(recipe: BuildRecipe) {
        rootDir.mkdirs()
        val temp = File(rootDir, "recipe.json.tmp")
        temp.writeText(SimpleJson.encode(encodeRecipe(recipe)), Charsets.UTF_8)
        if (!temp.renameTo(recipeFile)) {
            recipeFile.writeText(temp.readText(Charsets.UTF_8), Charsets.UTF_8)
            temp.delete()
        }
    }

    fun addOrReplaceSource(
        displayName: String,
        stagedFile: File,
        sha256: String,
        profile: SourceProfileSummary,
        replaceId: String? = null,
        nowMillis: Long = System.currentTimeMillis(),
    ): BuildRecipe {
        sourcesDir.mkdirs()
        val current = load()
        val existingIndex = if (replaceId != null) current.sources.indexOfFirst { it.id == replaceId } else -1
        val existing = if (existingIndex >= 0) current.sources[existingIndex] else null
        val id = existing?.id ?: generateId()
        val ext = when (profile.format) {
            SourceFormat.RIME_YAML -> ".dict.yaml"
            SourceFormat.SOGOU_SCEL -> ".scel"
            SourceFormat.PLAIN_TEXT -> ".txt"
        }
        val storedName = existing?.fileName ?: "$id$ext"
        val dest = File(sourcesDir, storedName)
        val tmp = File(sourcesDir, "$storedName.tmp")
        stagedFile.copyTo(tmp, overwrite = true)
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
        val preservedTier = existing?.fixedCostTier?.takeIf { profile.supportsFixedCost }
        val item = RecipeSource(
            id = id,
            displayName = displayName,
            fileName = storedName,
            sha256 = sha256,
            sizeBytes = dest.length(),
            enabled = if (existing != null) {
                existing.enabled && (profile.usable || preservedTier != null)
            } else {
                profile.usable
            },
            addedAtMillis = nowMillis,
            profile = profile,
            format = profile.format,
            fixedCostTier = preservedTier,
        )
        val updated = current.sources.toMutableList()
        if (existingIndex >= 0) {
            updated[existingIndex] = item
        } else {
            updated.add(item)
        }
        return current.copy(sources = updated).also(::save)
    }

    fun removeSource(id: String): BuildRecipe {
        val current = load()
        val target = current.sources.firstOrNull { it.id == id }
        if (target != null) {
            sourceFile(target).delete()
        }
        return current.copy(sources = current.sources.filterNot { it.id == id }).also(::save)
    }

    fun setSourceEnabled(id: String, enabled: Boolean): BuildRecipe {
        val current = load()
        val updated = current.sources.map { source ->
            val canEnable = source.profile.usable || (source.profile.supportsFixedCost && source.fixedCostTier != null)
            if (source.id == id && (!enabled || canEnable)) source.copy(enabled = enabled) else source
        }
        return current.copy(sources = updated).also(::save)
    }

    fun setSourceFixedCostTier(id: String, tier: FixedCostTier?): BuildRecipe {
        val current = load()
        val updated = current.sources.map { source ->
            if (source.id != id) {
                source
            } else if (tier != null && source.profile.supportsFixedCost) {
                source.copy(fixedCostTier = tier, enabled = true)
            } else {
                source.copy(fixedCostTier = null, enabled = source.enabled && source.profile.usable)
            }
        }
        return current.copy(sources = updated).also(::save)
    }

    fun moveSource(id: String, delta: Int): BuildRecipe {
        val current = load()
        val index = current.sources.indexOfFirst { it.id == id }
        if (index < 0) return current
        val targetIndex = (index + delta).coerceIn(0, current.sources.lastIndex)
        if (targetIndex == index) return current
        val updated = current.sources.toMutableList()
        val item = updated.removeAt(index)
        updated.add(targetIndex, item)
        return current.copy(sources = updated).also(::save)
    }

    fun updatePolicy(policy: BuildPolicy): BuildRecipe {
        require(policy.maxNewWords >= -1) { "Invalid maxNewWords" }
        require(policy.minWeight.isFinite() && policy.minWeight >= 0.0) { "Invalid minWeight" }
        val current = load()
        return current.copy(policy = policy).also(::save)
    }

    fun sourcesStorageBytes(): Long =
        sourcesDir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L

    fun workStorageBytes(): Long = directorySize(workDir)

    fun clearWorkCache() {
        workDir.deleteRecursively()
    }

    fun clearAllSources(): BuildRecipe {
        sourcesDir.deleteRecursively()
        val current = load()
        return current.copy(sources = emptyList()).also(::save)
    }

    private fun directorySize(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        return file.listFiles()?.sumOf(::directorySize) ?: 0L
    }

    private fun generateId(): String =
        "src_" + UUID.randomUUID().toString().replace("-", "").take(12)

    private fun encodeRecipe(recipe: BuildRecipe): Map<String, Any?> = mapOf(
        "schema_version" to 1,
        "policy" to mapOf(
            "max_new_words" to recipe.policy.maxNewWords,
            "min_weight" to recipe.policy.minWeight,
        ),
        "sources" to recipe.sources.map { source ->
            mapOf(
                "id" to source.id,
                "display_name" to source.displayName,
                "file_name" to source.fileName,
                "sha256" to source.sha256,
                "size_bytes" to source.sizeBytes,
                "enabled" to source.enabled,
                "added_at_millis" to source.addedAtMillis,
                "format" to source.format.name,
                "fixed_cost_tier" to source.fixedCostTier?.name,
                "profile" to mapOf(
                    "entries" to source.profile.entries,
                    "valid_weights" to source.profile.validWeights,
                    "reading_present" to source.profile.readingPresent,
                    "reading_missing" to source.profile.readingMissing,
                    "distinct_weights" to source.profile.distinctWeights,
                    "constant_weights" to source.profile.constantWeights,
                    "constant_weight_value" to source.profile.constantWeightValue,
                    "malformed_lines" to source.profile.malformedLines,
                    "skip_reason" to source.profile.skipReason?.name,
                    "schema_error" to source.profile.schemaError,
                    "format" to source.profile.format.name,
                    "meta_title" to source.profile.metaTitle,
                ),
            )
        },
    )

    @Suppress("UNCHECKED_CAST")
    private fun decodeRecipe(map: Map<String, Any?>): BuildRecipe {
        val policyMap = map["policy"] as? Map<String, Any?>
        val policy = if (policyMap != null) {
            BuildPolicy(
                maxNewWords = (policyMap["max_new_words"] as? Number)?.toInt()
                    ?: BuildPolicy.DEFAULT_MAX_NEW_WORDS,
                minWeight = (policyMap["min_weight"] as? Number)?.toDouble() ?: 0.0,
            )
        } else {
            BuildPolicy()
        }
        val sourcesList = (map["sources"] as? List<*>)?.mapNotNull { item ->
            val obj = item as? Map<String, Any?> ?: return@mapNotNull null
            val prof = obj["profile"] as? Map<String, Any?> ?: return@mapNotNull null
            val skipName = prof["skip_reason"] as? String
            val skipReason = skipName?.let { name ->
                SourceSkipReason.entries.firstOrNull { it.name == name }
            }
            val formatName = (obj["format"] as? String) ?: (prof["format"] as? String)
            val format = formatName?.let { name ->
                SourceFormat.entries.firstOrNull { it.name == name }
            } ?: SourceFormat.RIME_YAML
            val tierName = obj["fixed_cost_tier"] as? String
            val tier = tierName?.let { name ->
                FixedCostTier.entries.firstOrNull { it.name == name }
            }
            RecipeSource(
                id = obj["id"] as? String ?: return@mapNotNull null,
                displayName = obj["display_name"] as? String ?: return@mapNotNull null,
                fileName = obj["file_name"] as? String ?: return@mapNotNull null,
                sha256 = obj["sha256"] as? String ?: "",
                sizeBytes = (obj["size_bytes"] as? Number)?.toLong() ?: 0L,
                enabled = obj["enabled"] as? Boolean ?: true,
                addedAtMillis = (obj["added_at_millis"] as? Number)?.toLong() ?: 0L,
                format = format,
                fixedCostTier = tier,
                profile = SourceProfileSummary(
                    entries = (prof["entries"] as? Number)?.toInt() ?: 0,
                    validWeights = (prof["valid_weights"] as? Number)?.toInt() ?: 0,
                    readingPresent = (prof["reading_present"] as? Number)?.toInt() ?: 0,
                    readingMissing = (prof["reading_missing"] as? Number)?.toInt() ?: 0,
                    distinctWeights = (prof["distinct_weights"] as? Number)?.toInt() ?: 0,
                    constantWeights = prof["constant_weights"] as? Boolean ?: false,
                    constantWeightValue = (prof["constant_weight_value"] as? Number)?.toDouble(),
                    malformedLines = (prof["malformed_lines"] as? Number)?.toInt() ?: 0,
                    skipReason = skipReason,
                    schemaError = prof["schema_error"] as? String,
                    format = format,
                    metaTitle = prof["meta_title"] as? String,
                ),
            )
        }.orEmpty()
        return BuildRecipe(sources = sourcesList, policy = policy)
    }
}
