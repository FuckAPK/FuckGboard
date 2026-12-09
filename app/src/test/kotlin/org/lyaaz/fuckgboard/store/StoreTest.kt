package org.lyaaz.fuckgboard.store

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StoreTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun recipeStorePersistsOrderToggleReplaceAndPolicy() {
        val store = RecipeStore(temporary.newFolder("compiler"))
        val srcA = temporary.newFile("8105.dict.yaml").apply { writeText("a") }
        val srcB = temporary.newFile("base.dict.yaml").apply { writeText("bb") }
        val srcC = temporary.newFile("ext.dict.yaml").apply { writeText("ccc") }

        val validProfile = SourceProfileSummary(
            entries = 100, validWeights = 100, readingPresent = 100, readingMissing = 0,
            distinctWeights = 50, constantWeights = false,
        )
        val constantProfile = SourceProfileSummary(
            entries = 200, validWeights = 200, readingPresent = 200, readingMissing = 0,
            distinctWeights = 1, constantWeights = true, constantWeightValue = 100.0,
            skipReason = SourceSkipReason.CONSTANT_WEIGHTS,
        )

        var recipe = store.addOrReplaceSource("8105.dict.yaml", srcA, "a".repeat(64), validProfile, nowMillis = 1000L)
        recipe = store.addOrReplaceSource("base.dict.yaml", srcB, "b".repeat(64), validProfile, nowMillis = 2000L)
        recipe = store.addOrReplaceSource("ext.dict.yaml", srcC, "c".repeat(64), constantProfile, nowMillis = 3000L)

        assertEquals(3, recipe.sources.size)
        assertTrue(recipe.sources[0].activeForBuild)
        assertTrue(recipe.sources[1].activeForBuild)
        assertFalse(recipe.sources[2].activeForBuild)
        assertFalse(recipe.sources[2].enabled)

        // Move base ahead of 8105
        recipe = store.moveSource(recipe.sources[1].id, -1)
        assertEquals(listOf("base.dict.yaml", "8105.dict.yaml", "ext.dict.yaml"), recipe.sources.map { it.displayName })

        // Replacing base preserves its priority index 0
        val srcB2 = temporary.newFile("base-new.dict.yaml").apply { writeText("bbbb") }
        recipe = store.addOrReplaceSource(
            "base.dict.yaml", srcB2, "d".repeat(64), validProfile, replaceId = recipe.sources[0].id, nowMillis = 4000L,
        )
        assertEquals("base.dict.yaml", recipe.sources[0].displayName)
        assertEquals("d".repeat(64), recipe.sources[0].sha256)
        assertEquals(4L, store.sourceFile(recipe.sources[0]).length())

        // Toggling unusable source stays false
        recipe = store.setSourceEnabled(recipe.sources[2].id, true)
        assertFalse(recipe.sources[2].enabled)

        // Policy persists across reload
        store.updatePolicy(BuildPolicy(maxNewWords = 50_000, minWeight = 5.0))
        val reloaded = store.load()
        assertEquals(50_000, reloaded.policy.maxNewWords)
        assertEquals(5.0, reloaded.policy.minWeight, 0.0)
        assertEquals(3, reloaded.sources.size)
        assertEquals(SourceSkipReason.CONSTANT_WEIGHTS, reloaded.sources[2].profile.skipReason)
    }

    @Test fun patchMetadataStoreRoundTripsFullReport() {
        val store = PatchMetadataStore(temporary.newFolder("meta"))
        val meta = InstalledPatchMetadata(
            language = "zh_CN",
            resourceName = "pinyin_system_dictionary",
            installedAtMillis = 123456789L,
            outputSha256 = "f".repeat(64),
            outputBytes = 6622744L,
            originalBytes = 4891680L,
            baselineDirectory = "zh_CN_2026081806",
            baselineDependencies = mapOf(
                "pinyin_system_dictionary" to "1".repeat(64),
                "pinyin_token_v_3" to "2".repeat(64),
                "pinyin_fuzzy_expansion_default" to "3".repeat(64),
                "pinyin_bigram" to "4".repeat(64),
            ),
            sources = listOf(
                BuiltSourceSummary("8105.dict.yaml", "a".repeat(64), 8698, null),
                BuiltSourceSummary("ext.dict.yaml", "b".repeat(64), 0, "CONSTANT_WEIGHTS"),
            ),
            policy = BuildPolicy(maxNewWords = 100_000, minWeight = 0.0),
            stats = BuildStatsSummary(
                originalWords = 280725,
                newWords = 100000,
                newWordReadings = 100340,
                existingWordNewReadings = 1201,
                totalKeys = 644804,
                totalEdges = 384412,
                originalEdges = 282871,
                budgetSkipped = 290077,
                unsupportedSyllables = 2,
                unsupportedExamples = listOf(
                    UnsupportedSyllableExample("8105.dict.yaml", 42, "𤭢", listOf("cei")),
                ),
                originalWordBasesAdjusted = 672,
                newWordsWithLmId = 50,
                elapsedMillis = 17200L,
            ),
            calibrations = listOf(
                CalibrationSummary("8105.dict.yaml", 1, 8297, 241.42, -8.00, 11.95, 30.17),
            ),
        )
        store.save(meta)
        val loaded = store.load("zh_CN", "pinyin_system_dictionary")
        assertNotNull(loaded)
        assertEquals(meta, loaded)
        assertEquals(1, store.loadAllForLanguage("zh_CN").size)
        store.delete("zh_CN", "pinyin_system_dictionary")
        assertNull(store.load("zh_CN", "pinyin_system_dictionary"))
    }
}
