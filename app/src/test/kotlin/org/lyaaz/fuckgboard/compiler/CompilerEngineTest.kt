package org.lyaaz.fuckgboard.compiler

import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.exp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.align8
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.encodePacked
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.pad8
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.putU32
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.putU64
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.u32
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.vectorBytes
import org.lyaaz.fuckgboard.store.BuildPolicy
import org.lyaaz.fuckgboard.store.FixedCostTier
import org.lyaaz.fuckgboard.store.RecipeSource
import org.lyaaz.fuckgboard.store.SourceFormat
import org.lyaaz.fuckgboard.store.SourceSkipReason

/** End-to-end unit tests for calibration, budget selection, ID-migrating merge, and offline lookup. */
class CompilerEngineTest {
    @get:Rule val temporary = TemporaryFolder()

    /** Deterministic pure-JVM MarisaEngine that assigns lexicographical IDs so merge must truly migrate IDs. */
    private class FakeMarisaEngine : MarisaEngine {
        override fun buildTrie(keys: List<ByteArray>): MarisaBuildResult {
            val sorted = keys.mapIndexed { idx, bytes -> ByteKey(bytes) to idx }
                .sortedBy { it.first }
            val assignedIds = IntArray(keys.size)
            val orderedKeys = ArrayList<ByteArray>(keys.size)
            for ((newId, pair) in sorted.withIndex()) {
                assignedIds[pair.second] = newId
                orderedKeys.add(pair.first.bytes)
            }
            val blob = encodeFakeTrie(orderedKeys)
            return MarisaBuildResult(blob, assignedIds)
        }

        override fun readTrie(data: ByteArray, offset: Int, length: Int): MarisaReadResult {
            for (i in SystemDictionary.MAGIC.indices) {
                require(data[offset + i] == SystemDictionary.MAGIC[i]) { "Missing magic" }
            }
            var cursor = offset + 16
            val count = u32(data, cursor).toInt()
            cursor += 4
            val blob = ByteArrayOutputStream()
            val offsets = IntArray(count + 1)
            for (i in 0 until count) {
                val len = u32(data, cursor).toInt()
                cursor += 4
                blob.write(data, cursor, len)
                cursor += len
                offsets[i + 1] = blob.size()
            }
            val ioSize = align8(cursor - offset)
            return MarisaReadResult(blob.toByteArray(), offsets, ioSize, count + 1)
        }

        override fun lookupKey(data: ByteArray, offset: Int, length: Int, query: ByteArray): Int {
            val read = readTrie(data, offset, length)
            for (i in 0 until read.numKeys) {
                if (read.keyAt(i).contentEquals(query)) return i
            }
            return -1
        }

        fun encodeFakeTrie(keys: List<ByteArray>): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(SystemDictionary.MAGIC)
            val buf = ByteArray(4)
            putU32(buf, 0, keys.size.toLong())
            out.write(buf)
            for (key in keys) {
                putU32(buf, 0, key.size.toLong())
                out.write(buf)
                out.write(key)
            }
            return pad8(out.toByteArray())
        }
    }

    private fun buildSyntheticBaseline(
        engine: FakeMarisaEngine,
        dir: File,
        words: List<Triple<String, List<String>, Int>>, // (word, syllables, totalCost)
        syllables: Map<String, Int>,
    ) {
        dir.mkdirs()
        // 1. pinyin_token_v_3
        val tokenKeys = syllables.keys.map { it.toByteArray(Charsets.UTF_8) }
        val tokenTrie = engine.buildTrie(tokenKeys)
        val orderedMetas = IntArray(tokenKeys.size)
        for (i in tokenKeys.indices) {
            val syllable = String(tokenKeys[i], Charsets.UTF_8)
            orderedMetas[tokenTrie.assignedIds[i]] = (0x80 shl 16) or syllables.getValue(syllable)
        }
        val packedMeta = encodePacked(orderedMetas, 26)
        val tokenOut = ByteArrayOutputStream()
        tokenOut.write(pad8(byteArrayOf(22, 0, 0, 0) + "ForwardTokenDictionary".toByteArray()))
        val tHead = ByteArray(16)
        putU64(tHead, 0, tokenTrie.trieBytes.size.toLong())
        tokenOut.write(tHead)
        tokenOut.write(tokenTrie.trieBytes)
        val proto = ByteArray(8) // 0-length proto padded to 8
        tokenOut.write(proto)
        tokenOut.write(packedMeta)
        File(dir, "pinyin_token_v_3").writeBytes(tokenOut.toByteArray())

        // 2. pinyin_fuzzy_expansion_default (0 expansions)
        val fuzzyOut = ByteArrayOutputStream()
        fuzzyOut.write(pad8(byteArrayOf(21, 0, 0, 0) + "InMemoryTokenExpander".toByteArray()))
        fuzzyOut.write(ByteArray(8)) // 0-len proto
        fuzzyOut.write(ByteArray(8)) // source_count = 0
        fuzzyOut.write(encodePacked(IntArray(0), 26))
        fuzzyOut.write(encodePacked(IntArray(0), 2))
        fuzzyOut.write(encodePacked(IntArray(0), 24))
        File(dir, "pinyin_fuzzy_expansion_default").writeBytes(fuzzyOut.toByteArray())

        // 3. pinyin_bigram (two small tries)
        val bigramTrie1 = engine.buildTrie(listOf(words.first().first.toByteArray(Charsets.UTF_8))).trieBytes
        val bigramTrie2 = engine.buildTrie(listOf("I".toByteArray(Charsets.UTF_8))).trieBytes
        val seg1 = ByteArray(72)
        putU64(seg1, 48, 6L)
        val seg2Start = 32 + seg1.size + bigramTrie1.size
        val bgHeader = ByteArray(32)
        putU32(bgHeader, 12, seg2Start.toLong())
        val seg2 = ByteArray(72)
        putU64(seg2, 48, 58098L)
        val bgOut = ByteArrayOutputStream()
        bgOut.write(bgHeader)
        bgOut.write(seg1)
        bgOut.write(bigramTrie1)
        bgOut.write(seg2)
        bgOut.write(bigramTrie2)
        File(dir, "pinyin_bigram").writeBytes(bgOut.toByteArray())

        // 4. pinyin_system_dictionary
        val readingMap = LinkedHashMap<ByteKey, MutableList<Pair<ByteKey, Int>>>()
        val wordBase = LinkedHashMap<ByteKey, Int>()
        val allKeys = LinkedHashSet<ByteKey>()
        // Include one non-UTF8 special key to verify binary preservation!
        allKeys.add(ByteKey(byteArrayOf(0xEE.toByte(), 0x8C.toByte(), 0xFF.toByte())))
        for ((word, reading, total) in words) {
            val wKey = ByteKey(word.toByteArray(Charsets.UTF_8))
            val rKey = ByteKey(SyllableMapper.normalizeReading(reading, syllables))
            allKeys.add(wKey)
            allKeys.add(rKey)
            readingMap.getOrPut(rKey) { ArrayList() }.add(wKey to total)
            wordBase[wKey] = minOf(wordBase[wKey] ?: 255, minOf(255, total))
        }
        val keyList = allKeys.map { it.bytes }
        val built = engine.buildTrie(keyList)
        val count = keyList.size
        val byId = arrayOfNulls<ByteKey>(count)
        val idOf = HashMap<ByteKey, Int>()
        for (i in keyList.indices) {
            val bk = ByteKey(keyList[i])
            byId[built.assignedIds[i]] = bk
            idOf[bk] = built.assignedIds[i]
        }
        val types = IntArray(count)
        val props2 = ByteArrayOutputStream()
        val props5 = ByteArrayOutputStream()
        for (id in 0 until count) {
            val bk = byId[id]!!
            val base = wordBase[bk] ?: continue
            types[id] = 1
            props2.write(GboardWordMetadata.crc16(bk.bytes))
            val lm = if (bk.utf8() == words.first().first) 6 else 0
            props5.write(byteArrayOf(base.toByte(), (lm and 0xFF).toByte(), ((lm ushr 8) and 0xFF).toByte(), 0, 0))
        }
        val totalEdges = readingMap.values.sumOf { it.size }
        val links = IntArray(totalEdges)
        val edgeBytes = ByteArray(totalEdges + 1)
        val unary = ByteArray(count + 1 + totalEdges)
        unary[0] = 1
        var uPos = 1
        var ePos = 0
        for (id in 0 until count) {
            val cands = readingMap[byId[id]!!]?.sortedBy { it.second }.orEmpty()
            uPos += cands.size
            unary[uPos++] = 1
            for ((wKey, total) in cands) {
                links[ePos] = idOf.getValue(wKey)
                edgeBytes[ePos] = (total - wordBase.getValue(wKey)).toByte()
                ePos++
            }
        }
        val bv = GboardBitVector.encode(unary, select0 = false, select1 = true)
        val maxLink = links.maxOrNull() ?: 0
        val linkW = if (maxLink == 0) 0 else 32 - Integer.numberOfLeadingZeros(maxLink)
        val packedLinks = encodePacked(links, linkW)
        val packedTypes = encodePacked(types, 1)
        val typeBytes = ByteArray(count) { types[it].toByte() }
        fun sparse(values: ByteArray, width: Int): ByteArray {
            val last = typeBytes.indexOfLast { it == 1.toByte() }
            val sbv = GboardBitVector.encode(if (last >= 0) typeBytes.copyOf(last + 1) else ByteArray(0))
            val vb = vectorBytes(values)
            val body = 8 + sbv.size + vb.size
            val res = ByteArray(8 + body + 8)
            putU32(res, 0, (4 + body).toLong())
            putU64(res, 8, sbv.size.toLong())
            sbv.copyInto(res, 16)
            vb.copyInto(res, 16 + sbv.size)
            putU64(res, 8 + body, width.toLong())
            return res
        }
        val sysOut = ByteArrayOutputStream()
        sysOut.write(pad8(byteArrayOf(10, 0, 0, 0) + "MarisaTrie".toByteArray()))
        val h = ByteArray(24)
        putU64(h, 0, (links.size + 1).toLong())
        putU32(h, 8, 0x144L)
        putU32(h, 12, 1L)
        putU64(h, 16, packedLinks.size.toLong())
        sysOut.write(h)
        sysOut.write(packedLinks)
        sysOut.write(vectorBytes(edgeBytes))
        val bvL = ByteArray(8).also { putU64(it, 0, bv.size.toLong()) }
        sysOut.write(bvL)
        sysOut.write(bv)
        val th = ByteArray(16).also { putU64(it, 0, built.trieBytes.size.toLong()) }
        sysOut.write(th)
        sysOut.write(built.trieBytes)
        val tl = ByteArray(8).also { putU64(it, 0, packedTypes.size.toLong()) }
        sysOut.write(tl)
        sysOut.write(packedTypes)
        sysOut.write(sparse(props2.toByteArray(), 2))
        sysOut.write(sparse(props5.toByteArray(), 5))
        File(dir, "pinyin_system_dictionary").writeBytes(sysOut.toByteArray())
    }

    @Test fun fullPipelineCalibratesBudgetsPreservesAndSupportsLookup() {
        val engine = FakeMarisaEngine()
        val baselineDir = temporary.newFolder("zh_CN_test")
        val syllables = mapOf("ni" to 0xE35D, "hao" to 0xE209, "fa" to 0xE19B, "bu" to 0xE0A1)

        // Create 100 anchor words with negative log-weight -> cost relationship (train split > MIN_ANCHORS = 64).
        val baseWords = ArrayList<Triple<String, List<String>, Int>>()
        val rimeLines = StringBuilder("---\nname: test\nversion: \"1\"\nsort: by_weight\n...\n")
        for (i in 0 until 100) {
            val w = "词$i"
            val cost = 60 + i * 2 // 60..258
            val weight = exp((260.0 - cost) / 10.0)
            baseWords.add(Triple(w, listOf("ni", "hao"), cost))
            rimeLines.append("$w\tni hao\t${"%.2f".format(weight)}\n")
        }
        // Add existing word with a NEW lower-cost reading (forces base adjustment on existing word!)
        rimeLines.append("词99\tfa bu\t9999999\n")
        // Add 3 new words: one single char (prioritized), two multi-char with different weights
        rimeLines.append("新\tfa\t10\n")
        rimeLines.append("发布\tfa bu\t50000\n")
        rimeLines.append("低频词\tfa bu\t1\n")
        // Add an unsupported syllable entry
        rimeLines.append("生僻\tcei\t500\n")

        buildSyntheticBaseline(engine, baselineDir, baseWords, syllables)
        val rimeFile = temporary.newFile("test.dict.yaml").apply { writeText(rimeLines.toString()) }
        val profile = BuildEngine.profileSource(rimeFile)
        assertEquals(null, profile.skipReason)

        val src = RecipeSource(
            id = "src1", displayName = "test.dict.yaml", fileName = rimeFile.name,
            sha256 = BuildEngine.sha256(rimeFile), sizeBytes = rimeFile.length(),
            enabled = true, addedAtMillis = 1L, profile = profile,
        )

        val workDir = temporary.newFolder("work")
        val result = BuildEngine.build(
            language = "zh_CN",
            baselineDirName = "zh_CN_test",
            baselineDir = baselineDir,
            sources = listOf(src to rimeFile),
            policy = BuildPolicy(maxNewWords = 2, minWeight = 0.0), // Budget 2 -> picks '新' (1-char) + '发布' (lower cost), skips '低频词'
            workDir = workDir,
            engine = engine,
            stagingStoreFactory = { InMemoryStagingStore() },
        )

        val stats = result.metadata.stats
        assertEquals(100, stats.originalWords)
        assertEquals(2, stats.newWords)
        assertEquals(1, stats.existingWordNewReadings)
        assertEquals(1, stats.budgetSkipped)
        assertEquals(1, stats.unsupportedSyllables)
        assertEquals(1, stats.originalWordBasesAdjusted)
        assertTrue(result.metadata.calibrations.isNotEmpty())

        // Verify offline lookup finds added word and adjusted existing word
        val lookup = OfflineLookupSession.open(
            dictionaryFile = result.outputFile,
            tokenFile = File(baselineDir, "pinyin_token_v_3"),
            fuzzyFile = File(baselineDir, "pinyin_fuzzy_expansion_default"),
            flypyFile = null,
            engine = engine,
        )
        val faBuCandidates = lookup.lookup("fa bu", LookupInputMode.PINYIN)
        val wordsFound = faBuCandidates.map { it.word }
        assertTrue(wordsFound.contains("发布"))
        assertTrue(wordsFound.contains("词99"))
        assertTrue(!wordsFound.contains("低频词"))
    }

    @Test fun constantWeightSourceIsClassifiedAsSkipped() {
        val file = temporary.newFile("ext.dict.yaml").apply {
            writeText("---\nname: ext\n...\n测试\tce shi\t100\n词条\tci tiao\t100\n")
        }
        val profile = BuildEngine.profileSource(file)
        assertEquals(SourceSkipReason.CONSTANT_WEIGHTS, profile.skipReason)
        assertEquals(100.0, profile.constantWeightValue)
    }

    @Test fun regressionRejectsConstantWeightsAndPositiveSlope() {
        val constant = List(70) { 1.0 to (100 + it) }
        assertThrows(IllegalArgumentException::class.java) {
            DictionaryPipeline.regress("s", 0, constant)
        }
        val positiveSlope = List(70) { (it + 1).toDouble() to (100 + it) }
        assertThrows(IllegalArgumentException::class.java) {
            DictionaryPipeline.regress("s", 0, positiveSlope)
        }
    }

    @Test fun lenientRimeAndFixedPriorityTextSourceBuildWithoutRegressionAnchors() {
        val engine = FakeMarisaEngine()
        val baselineDir = temporary.newFolder("zh_CN_fixed")
        val syllables = mapOf("ni" to 0xE35D, "hao" to 0xE209, "fa" to 0xE19B, "bu" to 0xE0A1)
        val baseWords = listOf(
            Triple("你好", listOf("ni", "hao"), 120),
            Triple("发布", listOf("fa", "bu"), 180),
        )
        buildSyntheticBaseline(engine, baselineDir, baseWords, syllables)

        // Lenient Rime with extra real-world headers, stem column, tone marks, and constant weights
        val rimeExt = temporary.newFile("ext.dict.yaml").apply {
            writeText(
                """
                ---
                name: ext
                version: "2026"
                use_preset_vocabulary: true
                max_phrase_length: 7
                columns:
                  - text
                  - code
                  - weight
                  - stem
                ...
                你好	nǐ hǎo	100	extra
                拟好	ni3 hao3	100	extra
                """.trimIndent(),
            )
        }
        val rimeProfile = BuildEngine.profileSource(rimeExt)
        assertEquals(SourceFormat.RIME_YAML, rimeProfile.format)
        assertEquals(SourceSkipReason.CONSTANT_WEIGHTS, rimeProfile.skipReason)
        assertTrue(rimeProfile.supportsFixedCost)

        // Personal weightless Sogou/Fcitx text list
        val personalTxt = temporary.newFile("personal.txt").apply {
            writeText(
                """
                # personal terms
                'fa'bu 法布
                发部	fa'bu
                """.trimIndent(),
            )
        }
        val txtProfile = BuildEngine.profileSource(personalTxt)
        assertEquals(SourceFormat.PLAIN_TEXT, txtProfile.format)
        assertEquals(SourceSkipReason.NO_VALID_WEIGHTS, txtProfile.skipReason)
        assertTrue(txtProfile.supportsFixedCost)

        // Index file with import_tables gives a friendly schema error
        val indexFile = temporary.newFile("rime_ice.dict.yaml").apply {
            writeText("---\nname: rime_ice\nimport_tables:\n  - 8105\n  - base\n...\n")
        }
        val indexProfile = BuildEngine.profileSource(indexFile)
        assertEquals(SourceSkipReason.SCHEMA_ERROR, indexProfile.skipReason)
        assertTrue(indexProfile.schemaError.orEmpty().contains("import_tables"))

        val src1 = RecipeSource(
            id = "s1", displayName = "ext.dict.yaml", fileName = rimeExt.name,
            sha256 = BuildEngine.sha256(rimeExt), sizeBytes = rimeExt.length(),
            enabled = true, addedAtMillis = 1L, profile = rimeProfile,
            format = SourceFormat.RIME_YAML, fixedCostTier = FixedCostTier.LOW_SUPPLEMENT,
        )
        val src2 = RecipeSource(
            id = "s2", displayName = "personal.txt", fileName = personalTxt.name,
            sha256 = BuildEngine.sha256(personalTxt), sizeBytes = personalTxt.length(),
            enabled = true, addedAtMillis = 2L, profile = txtProfile,
            format = SourceFormat.PLAIN_TEXT, fixedCostTier = FixedCostTier.HIGH_PERSONAL,
        )

        val result = BuildEngine.build(
            language = "zh_CN",
            baselineDirName = "zh_CN_fixed",
            baselineDir = baselineDir,
            sources = listOf(src1 to rimeExt, src2 to personalTxt),
            policy = BuildPolicy(maxNewWords = -1, minWeight = 0.0),
            workDir = temporary.newFolder("work_fixed"),
            engine = engine,
            stagingStoreFactory = { InMemoryStagingStore() },
        )

        // 3 new words added ('拟好', '法布', '发部'); existing '你好' preserved at original cost 120!
        assertEquals(3, result.metadata.stats.newWords)
        assertEquals(1, result.metadata.stats.alreadyPresent)
        val lookup = OfflineLookupSession.open(
            dictionaryFile = result.outputFile,
            tokenFile = File(baselineDir, "pinyin_token_v_3"),
            fuzzyFile = File(baselineDir, "pinyin_fuzzy_expansion_default"),
            flypyFile = null,
            engine = engine,
        )
        val niHao = lookup.lookup("ni hao", LookupInputMode.PINYIN)
        assertEquals(120, niHao.first { it.word == "你好" }.totalCost)
        assertEquals(FixedCostTier.LOW_SUPPLEMENT.targetCost, niHao.first { it.word == "拟好" }.totalCost)
        val faBu = lookup.lookup("fa bu", LookupInputMode.PINYIN)
        assertEquals(FixedCostTier.HIGH_PERSONAL.targetCost, faBu.first { it.word == "法布" }.totalCost)
        assertEquals(FixedCostTier.HIGH_PERSONAL.targetCost, faBu.first { it.word == "发部" }.totalCost)
        assertEquals(180, faBu.first { it.word == "发布" }.totalCost)

        // Verify streaming previewEntries supports limit truncation and word/pinyin filtering.
        val limited = SourceAdapters.previewEntries(personalTxt, SourceFormat.PLAIN_TEXT, limit = 1)
        assertEquals(1, limited.entries.size)
        assertTrue(limited.truncated)
        val filtered = SourceAdapters.previewEntries(rimeExt, SourceFormat.RIME_YAML, query = "拟好")
        assertEquals(listOf("拟好"), filtered.entries.map { it.text })
        assertEquals("ni hao", filtered.entries.single().reading)
    }
}
