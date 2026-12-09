package org.lyaaz.fuckgboard.compiler

import java.io.BufferedReader
import java.io.StringReader
import java.nio.charset.CharacterCodingException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlainTextDictParserTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun normalizerTrimsLowercasesAndRemovesAllAsciiToneDigits() {
        for (tone in '0'..'5') {
            assertEquals("ni", PinyinNormalizer.normalizeSyllable(" \tNI$tone\r\n"))
        }
        assertEquals("hao", PinyinNormalizer.normalizeSyllable("HAO123045"))
        assertEquals("", PinyinNormalizer.normalizeSyllable("  "))
        assertEquals("", PinyinNormalizer.normalizeSyllable("012345"))
    }

    @Test
    fun normalizerMapsEveryUnicodeToneMarkIncludingUppercase() {
        val groups = mapOf(
            "āáǎà" to "a",
            "ēéěè" to "e",
            "īíǐì" to "i",
            "ōóǒò" to "o",
            "ūúǔù" to "u",
            "ǖǘǚǜü" to "v",
            "ńňǹ" to "n",
            "ḿ" to "m",
        )
        for ((marks, expected) in groups) {
            for (mark in marks) {
                assertEquals(expected, PinyinNormalizer.normalizeSyllable(mark.toString()))
                assertEquals(expected, PinyinNormalizer.normalizeSyllable(mark.uppercase()))
            }
        }
        assertEquals("zhong", PinyinNormalizer.normalizeSyllable("Zhōng1"))
    }

    @Test
    fun normalizerTreatsUmlautColonAndVAsEquivalent() {
        for (raw in listOf("lǜ", "LÜ4", "lu:4", "LU:4", "lv4")) {
            assertEquals("lv", PinyinNormalizer.normalizeSyllable(raw))
        }
        assertEquals("nve", PinyinNormalizer.normalizeSyllable("nüè"))
    }

    @Test
    fun normalizerDoesNotStripOtherDigitsOrInternalToneDigits() {
        for (raw in listOf("ma6", "ma7", "ma8", "ma9", "ni３", "n3i", "ni3!")) {
            assertEquals(raw, PinyinNormalizer.normalizeSyllable(raw))
        }
    }

    @Test
    fun normalizerSplitsWhitespaceAndApostrophesWithoutEmptySyllables() {
        assertEquals(
            listOf("ni", "hao", "lv", "nve", "m", "n"),
            PinyinNormalizer.splitAndNormalize("  ''Nǐ3''hǎo4\tLU:4\nNÜÈ\u00a0Ḿ\u3000Ǹ' "),
        )
        assertEquals(emptyList<String>(), PinyinNormalizer.splitAndNormalize("\t'  ''\n"))
        assertEquals(emptyList<String>(), PinyinNormalizer.splitAndNormalize(""))
        assertEquals(listOf("ni"), PinyinNormalizer.splitAndNormalize("0'ni3'5"))
    }

    @Test
    fun tsvTwoColumnsHaveReadingsButNoInventedWeight() {
        assertEquals(
            listOf(
                RimeEntry("你好", listOf("ni", "hao"), null, 1, WeightStatus.MISSING, null, "ni hao"),
                RimeEntry("女儿", listOf("nv", "er"), null, 2, WeightStatus.MISSING, null, "'nǚ'ér"),
            ),
            entries("你好\tni hao\n女儿\t'nǚ'ér"),
        )
    }

    @Test
    fun tsvThreeColumnsPreserveRawFieldsAndNormalizeReadings() {
        assertEquals(
            RimeEntry("你好", listOf("ni", "hao"), 500.0, 1, WeightStatus.VALID, " 500 ", " NǏ3 HǍO3 "),
            entries(" 你好 \t NǏ3 HǍO3 \t 500 ").single(),
        )
        assertEquals(listOf("ni", "hao"), entries("你好\t'ni'hao\t500").single().reading)
    }

    @Test
    fun sogouApostropheCodeFirstWorksWithTabsAndSpaces() {
        for (separator in listOf("\t", " ", "   ")) {
            val unweighted = entries("'ni'hao${separator}你好").single()
            assertEquals("你好", unweighted.text)
            assertEquals(listOf("ni", "hao"), unweighted.reading)
            assertEquals("'ni'hao", unweighted.rawCode)
            assertEquals(WeightStatus.MISSING, unweighted.weightStatus)
            assertNull(unweighted.weight)
            val weighted = entries("'ni3'hao3${separator}你好${separator}500").single()
            assertEquals("你好", weighted.text)
            assertEquals(listOf("ni", "hao"), weighted.reading)
            assertEquals(500.0, weighted.weight)
        }
    }

    @Test
    fun fcitxAndLibpinyinApostrophesWorkWithAndWithoutLeadingQuoteOrWeight() {
        for (code in listOf("ni'hao", "'ni'hao", "'NǏ'HǍO")) {
            val unweighted = entries("你好 $code").single()
            assertEquals(listOf("ni", "hao"), unweighted.reading)
            assertEquals(WeightStatus.MISSING, unweighted.weightStatus)
            val weighted = entries("你好 $code 500").single()
            assertEquals(listOf("ni", "hao"), weighted.reading)
            assertEquals(500.0, weighted.weight)
            assertEquals("500", weighted.rawWeight)
        }
    }

    @Test
    fun spaceSeparatedWeightedReadingsCanContainMultipleSyllables() {
        val result = entries("你好 NI3 hao3 500\n中国人 zhong guo ren 1.25e2\nASCII ni hao 2")
        assertEquals(listOf("你好", "中国人", "ASCII"), result.map { it.text })
        assertEquals(
            listOf(listOf("ni", "hao"), listOf("zhong", "guo", "ren"), listOf("ni", "hao")),
            result.map { it.reading },
        )
        assertEquals(listOf(500.0, 125.0, 2.0), result.map { it.weight })
        assertTrue(result.all { it.weightStatus == WeightStatus.VALID })
    }

    @Test
    fun spaceSeparatedUnweightedReadingsRequireNonAsciiText() {
        val input = "你好 ni hao\n中国人 zhong guo ren\n女 lu:4\n中文 ni3\nASCII ni hao"
        val result = entries(input)
        assertEquals(listOf("你好", "中国人", "女", "中文"), result.map { it.text })
        assertEquals(listOf("lv"), result[2].reading)
        assertEquals(listOf("ni"), result[3].reading)
        assertTrue(result.all { it.weightStatus == WeightStatus.MISSING && it.weight == null })
        assertEquals(1, profile(input).malformedLines)
    }

    @Test
    fun unicodeWhitespaceSeparatesSpaceRows() {
        val entry = entries("  你好\u3000ni3\u00a0hao3\u0085500  ").single()
        assertEquals("你好", entry.text)
        assertEquals(listOf("ni", "hao"), entry.reading)
        assertEquals(500.0, entry.weight)
    }

    @Test
    fun bomBlankLinesAndBothCommentPrefixesPreservePhysicalLineNumbers() {
        val input = "\uFEFF# first\r\n\r\n  ; second\r\n\t # third\r\n你好\tni hao\t5\r\n"
        val result = entries(input)
        assertEquals(1, result.size)
        assertEquals(5, result.single().line)
        assertEquals(PlainTextProfile(1, 1, 0, 1, 1, 5.0, 5.0, true, 0), profile(input))
        assertEquals(result, entries(input.replace("\r\n", "\r")))
        assertEquals("你好", entries("\uFEFF你好\tni hao").single().text)
    }

    @Test
    fun bomIsOnlyRemovedAtTheBeginningOfTheStream() {
        val result = entries("你好\tni hao\n\uFEFF文本\twen ben")
        assertEquals("\uFEFF文本", result[1].text)
        assertEquals("\uFEFF你好", entries("\uFEFF\uFEFF你好\tni hao").single().text)
    }

    @Test
    fun fileAndReaderOverloadsAgreeForUtf8WithAndWithoutBom() {
        for (bom in listOf("", "\uFEFF")) {
            val input = "${bom}; comment\n你好\t'nǐ'hǎo\t500\n世界 shi jie\n仅文本\n坏\t字段\t1\t多余"
            val file = temporaryFolder.newFile()
            file.writeText(input, Charsets.UTF_8)
            val result = mutableListOf<RimeEntry>()
            PlainTextDictParser.forEachEntry(file, result::add)
            assertEquals(entries(input), result)
            assertEquals(profile(input), PlainTextDictParser.profile(file))
        }
    }

    @Test
    fun invalidUtf8IsReportedByBothFileOverloads() {
        val file = temporaryFolder.newFile()
        file.writeBytes(byteArrayOf(0xc3.toByte(), 0x28))
        assertThrows(CharacterCodingException::class.java) { PlainTextDictParser.forEachEntry(file) {} }
        assertThrows(CharacterCodingException::class.java) { PlainTextDictParser.profile(file) }
    }

    @Test
    fun missingReadingsRemainMissingInTextOnlyAndEmptyCodeRows() {
        val input = "仅文本\n缺音\t\n有权重\t\t12\n空分隔\t'''\t"
        val result = entries(input)
        assertEquals(listOf("仅文本", "缺音", "有权重", "空分隔"), result.map { it.text })
        assertTrue(result.all { it.reading == null })
        assertNull(result[0].rawCode)
        assertEquals("", result[1].rawCode)
        assertEquals(12.0, result[2].weight)
        assertEquals("", result[3].rawWeight)
        assertEquals(PlainTextProfile(4, 0, 4, 1, 1, 12.0, 12.0, true, 0), profile(input))
    }

    @Test
    fun invalidWeightsAreClassifiedWithoutDroppingExplicitlyDelimitedEntries() {
        val cases = listOf(
            "" to WeightStatus.MISSING,
            "  " to WeightStatus.MISSING,
            "bad" to WeightStatus.NON_NUMERIC,
            "1%" to WeightStatus.NON_NUMERIC,
            "NaN" to WeightStatus.NON_FINITE,
            "Infinity" to WeightStatus.NON_FINITE,
            "-Infinity" to WeightStatus.NON_FINITE,
            "1e309" to WeightStatus.NON_FINITE,
            "0" to WeightStatus.NON_POSITIVE,
            "-0.0" to WeightStatus.NON_POSITIVE,
            "-12" to WeightStatus.NON_POSITIVE,
            "1e-999" to WeightStatus.NON_POSITIVE,
        )
        val input = cases.joinToString("\n") { (raw, _) -> "你好\tni hao\t$raw" }
        val result = entries(input)
        assertEquals(cases.map { it.second }, result.map { it.weightStatus })
        assertEquals(cases.map { it.first }, result.map { it.rawWeight })
        assertTrue(result.all { it.weight == null && it.reading == listOf("ni", "hao") })
        assertEquals(PlainTextProfile(cases.size, cases.size, 0, 0, 0, null, null, false, 0), profile(input))
    }

    @Test
    fun apostropheSpaceRowsAlsoRetainInvalidAndZeroWeights() {
        val result = entries("你好 ni'hao 0\n你好 'ni'hao bad\n'ni'hao 你好 NaN")
        assertEquals(
            listOf(WeightStatus.NON_POSITIVE, WeightStatus.NON_NUMERIC, WeightStatus.NON_FINITE),
            result.map { it.weightStatus },
        )
        assertTrue(result.all { it.weight == null })
        assertEquals(0, profile("你好 ni'hao 0").malformedLines)
    }

    @Test
    fun positiveFiniteWeightsIncludeDecimalsAndExponents() {
        val result = entries("一\tyi\t0.25\n二\ter\t+2.5e2\n三 san 1e-3")
        assertEquals(listOf(0.25, 250.0, 0.001), result.map { it.weight })
        assertTrue(result.all { it.weightStatus == WeightStatus.VALID })
    }

    @Test
    fun profileCountsDistinctValidWeightsAndExtremaOnly() {
        val input = listOf(
            "# comment",
            "一\tyi\t4",
            "二\ter\t2",
            "三\tsan\t4.0",
            "四\tsi\t9",
            "五\twu\t0",
            "六\tliu\tbad",
            "七\tqi\tNaN",
            "八\tba",
            "无音\t\t3",
            "仅文本",
            "坏\t多\t1\t列",
        ).joinToString("\n")
        assertEquals(PlainTextProfile(10, 8, 2, 5, 4, 2.0, 9.0, false, 1), profile(input))
    }

    @Test
    fun constantWeightsUseDistinctValidValuesNotEntryCount() {
        assertEquals(
            PlainTextProfile(4, 4, 0, 2, 1, 7.0, 7.0, true, 0),
            profile("一\tyi\t7\n二\ter\t7.0\n三\tsan\t0\n四\tsi"),
        )
        assertTrue(profile("一\tyi\t7").constantWeights)
        assertFalse(profile("一\tyi\t7\n二\ter\t8").constantWeights)
    }

    @Test
    fun emptyAndCommentOnlyInputsHaveNoWeightRangeOrConstantWeights() {
        for (input in listOf("", "\uFEFF", " \n\t\n# comment\n ; comment\n")) {
            assertEquals(emptyList<RimeEntry>(), entries(input))
            assertEquals(PlainTextProfile(0, 0, 0, 0, 0, null, null, false, 0), profile(input))
        }
    }

    @Test
    fun malformedRowsAreSkippedAndCountedWithoutSwallowingLaterEntries() {
        val malformed = listOf(
            "\tni hao\t500",
            "'ni'hao\t\t500",
            "你好\tni hao\t500\textra",
            "你好\tni hao\t500\t",
            "'ni'hao",
            "'ni'hao 你好 500 extra",
            "你好 ni'hao 500 extra",
            "你好 ni hao !",
            "你好 ni3 hao7",
            "你好 nǐ hǎo",
            "ASCII ni hao",
            "你好 ni hao 0",
            "你好 ni hao -1",
            "你好 ni hao NaN",
            "你好 ni hao Infinity",
        )
        val input = malformed.joinToString("\n") + "\n正常\tzheng chang\t1"
        val result = entries(input)
        assertEquals(listOf("正常"), result.map { it.text })
        assertEquals(malformed.size + 1, result.single().line)
        assertEquals(malformed.size, profile(input).malformedLines)
    }

    @Test
    fun tabsTakePrecedenceOverSpaceFormatHeuristics() {
        val result = entries("你好 世界\tni hao shi jie\t10\n你好 ni hao\t\t")
        assertEquals(listOf("你好 世界", "你好 ni hao"), result.map { it.text })
        assertEquals(listOf("ni", "hao", "shi", "jie"), result[0].reading)
        assertNull(result[1].reading)
    }

    @Test
    fun readerOverloadsDoNotCloseCallerOwnedReaders() {
        for (profiling in listOf(false, true)) {
            val reader = TrackingReader("你好\tni hao\t1")
            if (profiling) PlainTextDictParser.profile(reader) else PlainTextDictParser.forEachEntry(reader) {}
            assertFalse(reader.closed)
            assertNull(reader.readLine())
            reader.close()
            assertTrue(reader.closed)
        }
    }

    @Test
    fun streamingStopsImmediatelyAndPropagatesCallbackFailureUnchanged() {
        var reads = 0
        val reader = object : BufferedReader(StringReader("")) {
            override fun readLine(): String {
                reads++
                check(reads == 1) { "Parser read ahead of the callback" }
                return "你好\tni hao\t1"
            }
        }
        val failure = IllegalStateException("consumer stopped")
        val thrown = assertThrows(IllegalStateException::class.java) {
            PlainTextDictParser.forEachEntry(reader) { throw failure }
        }
        assertSame(failure, thrown)
        assertEquals(1, reads)
        reader.close()
    }

    private fun entries(input: String): List<RimeEntry> {
        val result = mutableListOf<RimeEntry>()
        BufferedReader(StringReader(input)).use { PlainTextDictParser.forEachEntry(it, result::add) }
        return result
    }

    private fun profile(input: String): PlainTextProfile =
        BufferedReader(StringReader(input)).use { PlainTextDictParser.profile(it) }

    private class TrackingReader(input: String) : BufferedReader(StringReader(input)) {
        var closed = false
            private set

        override fun close() {
            closed = true
            super.close()
        }
    }
}
