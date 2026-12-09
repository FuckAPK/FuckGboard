package org.lyaaz.fuckgboard.compiler

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import org.lyaaz.fuckgboard.store.BuildPolicy
import org.lyaaz.fuckgboard.store.BuildStatsSummary
import org.lyaaz.fuckgboard.store.InstalledPatchMetadata
import org.lyaaz.fuckgboard.store.RecipeSource
import org.lyaaz.fuckgboard.store.SourceProfileSummary
import org.lyaaz.fuckgboard.store.SourceSkipReason

enum class BuildStage {
    VERIFY_BASELINE,
    STAGE_INPUTS,
    CALIBRATE,
    MERGE_TRIE,
    VERIFY_OUTPUT,
}

data class BuildProgress(
    val stage: BuildStage,
    val detail: String? = null,
)

data class BuildArtifactResult(
    val outputFile: File,
    val metadata: InstalledPatchMetadata,
)

/** Orchestrates the 5-stage offline Gboard dictionary build and verification pipeline. */
object BuildEngine {
    const val MAIN_DICTIONARY_RESOURCE = "pinyin_system_dictionary"

    fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun profileSource(file: File, displayName: String = file.name): SourceProfileSummary =
        SourceAdapters.profile(file, displayName)

    fun build(
        language: String,
        baselineDirName: String,
        baselineDir: File,
        sources: List<Pair<RecipeSource, File>>,
        policy: BuildPolicy,
        workDir: File,
        engine: MarisaEngine,
        stagingStoreFactory: (File) -> EntryStagingStore,
        checkCancelled: () -> Unit = {},
        onProgress: (BuildProgress) -> Unit = {},
    ): BuildArtifactResult {
        val startedAt = System.currentTimeMillis()
        workDir.mkdirs()

        // Stage 1: Verify official baseline compatibility dynamically (no hardcoded single SHA-256).
        checkCancelled()
        onProgress(BuildProgress(BuildStage.VERIFY_BASELINE, baselineDirName))
        val mainFile = File(baselineDir, "pinyin_system_dictionary")
        val tokenFile = File(baselineDir, "pinyin_token_v_3")
        val fuzzyFile = File(baselineDir, "pinyin_fuzzy_expansion_default")
        val bigramFile = File(baselineDir, "pinyin_bigram")
        for (req in listOf(mainFile, tokenFile, fuzzyFile, bigramFile)) {
            require(req.isFile) { "缺少必需的官方基线资源：${req.name}" }
        }
        var mainBytes: ByteArray? = mainFile.readBytes()
        val originalBytesSize = mainBytes!!.size.toLong()
        var tokenBytes: ByteArray? = tokenFile.readBytes()
        var fuzzyBytes: ByteArray? = fuzzyFile.readBytes()
        var bigramBytes: ByteArray? = bigramFile.readBytes()

        val baselineDeps = linkedMapOf(
            "pinyin_system_dictionary" to sha256(mainBytes),
            "pinyin_token_v_3" to sha256(tokenBytes!!),
            "pinyin_fuzzy_expansion_default" to sha256(fuzzyBytes!!),
            "pinyin_bigram" to sha256(bigramBytes!!),
        )

        val original = SystemDictionary.parse(mainBytes, engine)
        mainBytes = null
        require(original.propertyWidth == 5) {
            "当前 Gboard 官方主词库属性宽度为 ${original.propertyWidth}（仅支持 5 字节记录格式）"
        }
        original.verifyAllWordCrcs()
        var syllableMapping: Map<String, Int>? = SyllableMapper.load(tokenBytes, fuzzyBytes, engine)
        tokenBytes = null
        fuzzyBytes = null
        var lmVocabulary: BigramVocabulary? = BigramVocabulary.load(bigramBytes, engine)
        bigramBytes = null

        // Stage 2: Profile & stage inputs across all supported formats.
        checkCancelled()
        onProgress(BuildProgress(BuildStage.STAGE_INPUTS))
        val pipelineSources = sources.map { (src, file) ->
            checkCancelled()
            onProgress(BuildProgress(BuildStage.STAGE_INPUTS, src.displayName))
            PipelineSourceInput(
                id = src.id,
                displayName = src.displayName,
                sha256 = sha256(file),
                file = file,
                profile = SourceAdapters.profile(file, src.displayName),
                format = src.format,
                fixedCostTier = src.fixedCostTier,
            )
        }
        val fixedCostBySource = pipelineSources.mapNotNull { src ->
            src.fixedCostTier?.let { tier -> src.displayName to tier.targetCost }
        }.toMap()

        val dbFile = File(workDir, "weights.sqlite3")
        val stagingOutcome: StagingOutcome
        val models: Map<Pair<String, Int>, CalibrationModel>
        val decisions: Map<String, Int>
        val additions: List<AdditionEntry>

        stagingStoreFactory(dbFile).use { store ->
            stagingOutcome = DictionaryPipeline.stageInputs(
                store = store,
                sources = pipelineSources,
                syllableMapping = syllableMapping!!,
                original = original,
                policy = policy,
                checkCancelled = checkCancelled,
                onSourceProgress = { name -> onProgress(BuildProgress(BuildStage.STAGE_INPUTS, name)) },
            )
            syllableMapping = null

            // Stage 3: Calibrate & budget selection.
            checkCancelled()
            onProgress(BuildProgress(BuildStage.CALIBRATE))
            models = DictionaryPipeline.calibrate(store, fixedCostSources = fixedCostBySource.keys)
            require(models.isNotEmpty() || fixedCostBySource.isNotEmpty()) {
                "没有找到足够的有效权重锚点进行回归标定（每个自动标定来源至少需要 ${DictionaryPipeline.MIN_ANCHORS} 个与原词库匹配的词条；小词库可在构建页点击“指定固定优先级”后启用）"
            }
            decisions = DictionaryPipeline.scoreAndSelect(
                store = store,
                models = models,
                maxNewWords = policy.maxNewWords,
                fixedCostBySource = fixedCostBySource,
                checkCancelled = checkCancelled,
            )
            additions = store.collectSelectedAdditions()
        }

        // Stage 4: Rebuild MARISA trie and stream container directly to outputFile.
        checkCancelled()
        onProgress(BuildProgress(BuildStage.MERGE_TRIE))
        val outputFile = File(workDir, "$MAIN_DICTIONARY_RESOURCE.built")
        val mergeResult = DictionaryMerger.mergeToFile(
            original = original,
            additions = additions,
            lmVocabulary = lmVocabulary!!,
            outputFile = outputFile,
            engine = engine,
            checkCancelled = checkCancelled,
        )
        lmVocabulary = null

        // Stage 5: Re-parse persisted output and verify full preservation + CRCs.
        checkCancelled()
        onProgress(BuildProgress(BuildStage.VERIFY_OUTPUT))
        val persistedBytes = outputFile.readBytes()
        require(sha256(persistedBytes) == mergeResult.sha256) { "写出的词库文件哈希校验失败" }
        val merged = SystemDictionary.parse(persistedBytes, engine)
        DictionaryMerger.verifyPreserved(original, merged, additions, checkCancelled)

        val elapsedMillis = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
        val metadata = InstalledPatchMetadata(
            language = language,
            resourceName = MAIN_DICTIONARY_RESOURCE,
            installedAtMillis = System.currentTimeMillis(),
            outputSha256 = mergeResult.sha256,
            outputBytes = mergeResult.byteSize,
            originalBytes = originalBytesSize,
            baselineDirectory = baselineDirName,
            baselineDependencies = baselineDeps,
            sources = stagingOutcome.sourceSummaries,
            policy = policy,
            stats = BuildStatsSummary(
                originalWords = original.wordCount,
                newWords = mergeResult.stats.newWords,
                newWordReadings = decisions["add_new_word"] ?: 0,
                existingWordNewReadings = decisions["add_existing_word_reading"] ?: 0,
                totalKeys = mergeResult.stats.keys,
                totalEdges = mergeResult.stats.candidateEdges,
                originalEdges = original.links.size,
                budgetSkipped = decisions["skip_new_word_budget"] ?: 0,
                unsupportedSyllables = stagingOutcome.unsupportedSyllables,
                unsupportedExamples = stagingOutcome.unsupportedExamples,
                originalWordBasesAdjusted = mergeResult.stats.originalWordBasesAdjusted,
                newWordsWithLmId = mergeResult.stats.newWordsWithExistingLmId,
                elapsedMillis = elapsedMillis,
                alreadyPresent = decisions["already_present"] ?: 0,
            ),
            calibrations = models.values.map { it.toSummary() },
        )
        return BuildArtifactResult(outputFile = outputFile, metadata = metadata)
    }
}
