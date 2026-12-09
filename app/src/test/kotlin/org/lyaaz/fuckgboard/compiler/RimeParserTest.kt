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

class RimeParserTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun defaultColumnsPreserveRawFieldsAndPhysicalLines() {
        val input = listOf(
            "# preamble",
            "",
            "---",
            "# header comment",
            "name: plain # ignored",
            "...",
            " 你好 \t ni   hao \t 12.5 ",
            "词\tci",
            "尾\t\t",
        ).joinToString("\n")
        assertEquals(
            listOf(
                RimeEntry(" 你好 ", listOf("ni", "hao"), 12.5, 7, WeightStatus.VALID, " 12.5 ", " ni   hao "),
                RimeEntry("词", listOf("ci"), null, 8, WeightStatus.MISSING, null, "ci"),
                RimeEntry("尾", null, null, 9, WeightStatus.MISSING, "", ""),
            ),
            entries(input),
        )
        val report = profile(input)
        assertEquals(RimeSchema(listOf("text", "code", "weight"), mapOf("name" to "plain"), 3, 6), report.schema)
        assertEquals(2, report.preambleLines)
        assertEquals(4, report.headerLines)
        assertEquals(9, report.totalLines)
    }

    @Test
    fun twoColumnSchemaInterpretsSecondFieldOnlyAsWeight() {
        val input = dictionary("你好\t20", "缺失\t", "只有文本", header = "columns: [text, weight]")
        assertEquals(
            listOf(
                RimeEntry("你好", null, 20.0, 4, WeightStatus.VALID, "20", null),
                RimeEntry("缺失", null, null, 5, WeightStatus.MISSING, "", null),
                RimeEntry("只有文本", null, null, 6, WeightStatus.MISSING, null, null),
            ),
            entries(input),
        )
        val report = profile(input)
        assertEquals(listOf("text", "weight"), report.schema.columns)
        assertEquals(3, report.readingMissing)
        assertEquals(2, report.missingReadingAndWeight)
    }

    @Test
    fun blockColumnsSupportReorderingCommentsAndQuotedNames() {
        val input = dictionary(
            "5\tni hao\t你好",
            "7\tni",
            "整行保留",
            header = "columns: # block\n  - 'weight'\n\n  # comment\n  - \"code\" # token\n  - text\nsort: original",
        )
        val report = profile(input)
        assertEquals(listOf("weight", "code", "text"), report.schema.columns)
        assertEquals(mapOf("sort" to "original"), report.schema.metadata)
        assertEquals(2, report.entries)
        assertEquals(mapOf("missing_text" to 1), report.formatErrors)
        assertEquals("你好", entries(input)[0].text)
        assertEquals(listOf("ni", "hao"), entries(input)[0].reading)
        assertEquals(5.0, entries(input)[0].weight)
        assertEquals("整行保留", entries(input)[1].text)
    }

    @Test
    fun codeOnlyAndTextOnlySchemasDoNotInventWeights() {
        val withCode = entries(dictionary("你好\tni hao", header = "columns: [text, code]")).single()
        assertEquals(listOf("ni", "hao"), withCode.reading)
        assertNull(withCode.weight)
        assertNull(withCode.rawWeight)
        assertEquals(WeightStatus.MISSING, withCode.weightStatus)
        val textOnly = dictionary("原样 保留", "额外\t字段", header = "columns: [text]")
        assertEquals("原样 保留", entries(textOnly).single().text)
        assertEquals(mapOf("extra_fields" to 1), profile(textOnly).formatErrors)
    }

    @Test
    fun inlineColumnsIgnoreEmptyCommaItemsLikePython() {
        val input = dictionary("字\t8", header = "columns: [ , 'text',, \"weight\", ] # comment")
        assertEquals(listOf("text", "weight"), profile(input).schema.columns)
        assertEquals(8.0, entries(input).single().weight)
    }

    @Test
    fun bomCrLfAndCrWorkForBothFileAndReaderOverloads() {
        val input = "\uFEFF# preamble\r\n---\r\nname: 测试\r\n...\r\n你好\tni hao\t4\r\n"
        val file = temporaryFolder.newFile("bom.dict.yaml")
        file.writeText(input, Charsets.UTF_8)
        val fromFile = mutableListOf<RimeEntry>()
        RimeParser.forEachEntry(file, fromFile::add)
        assertEquals(entries(input), fromFile)
        assertEquals(profile(input), RimeParser.profile(file))
        assertEquals(5, RimeParser.profile(file).totalLines)
        val crOnly = input.replace("\r\n", "\r")
        assertEquals(fromFile, entries(crOnly))
        assertEquals(profile(input), profile(crOnly))
        assertEquals(listOf("text", "code", "weight"), profile("\uFEFF---\n...").schema.columns)
    }

    @Test
    fun bomIsRemovedOnlyOnceAtStartOfStream() {
        val input = dictionary("\uFEFF文本\tcode\t1")
        assertEquals("\uFEFF文本", entries(input).single().text)
        assertSchemaError("\uFEFF\uFEFF---\n...", 1, "expected --- before dictionary metadata")
        assertSchemaError("# first\n\uFEFF---\n...", 2, "expected --- before dictionary metadata")
    }

    @Test
    fun quotedScalarsFollowJsonAndSingleQuoteRules() {
        val header = """
            name: "dict\u0020\"name\"\\\/\b\f\n\r\t\uD83D\uDE00"# comment
            version: 'it''s # literal' # comment
            sort: original#literal # discarded
        """.trimIndent()
        val metadata = profile(dictionary(header = header)).schema.metadata
        assertEquals("dict \"name\"\\/\b\u000c\n\r\t😀", metadata["name"])
        assertEquals("it's # literal", metadata["version"])
        assertEquals("original#literal", metadata["sort"])
    }

    @Test
    fun scalarMetadataRemainsStringWithoutYamlTypeCoercion() {
        val report = profile(dictionary(header = "name: null\nversion: 1.20\nsort: true"))
        assertEquals(mapOf("name" to "null", "version" to "1.20", "sort" to "true"), report.schema.metadata)
        assertEquals("", profile(dictionary(header = "name: \"\"")).schema.metadata["name"])
        assertEquals("# literal", profile(dictionary(header = "name: # literal")).schema.metadata["name"])
    }

    @Test
    fun missingAndUnterminatedHeadersAreRejectedWithSourceAndLine() {
        assertSchemaError("", 0, "missing --- dictionary header")
        assertSchemaError("# comment\n\n", 2, "missing --- dictionary header")
        assertSchemaError("text\tcode\t1", 1, "expected --- before dictionary metadata")
        assertSchemaError("---", 1, "missing ... header terminator")
        assertSchemaError("---\nname: value\n# tail", 3, "missing ... header terminator")
        assertSchemaError("--- # not a marker\n...", 1, "expected --- before dictionary metadata")
        assertSchemaError("---\n... # not a marker", 2, "unsupported dictionary header field or syntax")
    }

    @Test
    fun unknownIndentedAndDuplicateHeaderKeysAreRejected() {
        for (header in listOf("unknown: value", "import_tables: [other]", " name: value", "Name: value", "- name")) {
            assertSchemaError(dictionary(header = header), 2, "unsupported dictionary header field or syntax")
        }
        for (key in listOf("name", "version", "sort")) {
            assertSchemaError(dictionary(header = "$key: a\n$key: b"), 3, "duplicate header field $key")
        }
        assertSchemaError(
            dictionary(header = "columns: [text]\ncolumns: [text, weight]"),
            3,
            "duplicate header field columns",
        )
        assertSchemaError(dictionary(header = "columns:\ncolumns: [text]"), 3, "duplicate header field columns")
    }

    @Test
    fun invalidColumnSchemasAndListSyntaxAreRejected() {
        for (columns in listOf("[]", "[, ,]", "[text, text]")) {
            assertSchemaError(dictionary(header = "columns: $columns"), 3, "columns must be nonempty and unique")
        }
        for (columns in listOf("[code, weight]", "[text, frequency]", "[Text]")) {
            assertSchemaError(
                dictionary(header = "columns: $columns"),
                3,
                "supported columns are text, code, weight; text is required",
            )
        }
        for (value in listOf("text", "{text: code}", "'text'")) {
            assertSchemaError(dictionary(header = "columns: $value"), 2, "columns must be a list")
        }
        for (value in listOf("[text", "[[text]]", "[text] garbage")) {
            assertSchemaError(dictionary(header = "columns: $value"), 2, "unsupported inline columns syntax")
        }
        for (item in listOf("  text", "  -", "  -text", "  key: value")) {
            assertSchemaError(dictionary(header = "columns:\n$item"), 3, "unsupported columns list syntax")
        }
        assertSchemaError(dictionary(header = "columns:"), 3, "columns must be nonempty and unique")
    }

    @Test
    fun nonScalarAndInvalidQuotedMetadataAreRejected() {
        assertSchemaError(dictionary(header = "name:"), 2, "empty metadata value is unsupported")
        for (value in listOf("[a]", "{a: b}", "&anchor value", "*alias", "!tag value", "|", ">", "a: b")) {
            assertSchemaError(dictionary(header = "name: $value"), 2, "only scalar header metadata is supported")
        }
        val invalidQuotes = listOf(
            "\"unterminated",
            "'unterminated",
            "\"ok\" trailing",
            "'ok' trailing",
            "\"bad\\q\"",
            "\"bad\\x41\"",
            "\"bad\\u123\"",
            "\"bad\\uZZZZ\"",
            "\"bad\\u１２３４\"",
            "\"literal\tcontrol\"",
        )
        for (value in invalidQuotes) {
            assertSchemaError(dictionary(header = "name: $value"), 2, "unsupported quoted metadata value")
        }
    }

    @Test
    fun everyWeightStatusPreservesRawInputAndOnlyValidWeightHasValue() {
        val cases = listOf(
            null to WeightStatus.MISSING,
            "" to WeightStatus.MISSING,
            "  " to WeightStatus.MISSING,
            "abc" to WeightStatus.NON_NUMERIC,
            "12%" to WeightStatus.NON_NUMERIC,
            "NaN" to WeightStatus.NON_FINITE,
            "+nAn" to WeightStatus.NON_FINITE,
            "Infinity" to WeightStatus.NON_FINITE,
            "-inF" to WeightStatus.NON_FINITE,
            "+INFINITY" to WeightStatus.NON_FINITE,
            "1e9999" to WeightStatus.NON_FINITE,
            "0" to WeightStatus.NON_POSITIVE,
            "-0.0" to WeightStatus.NON_POSITIVE,
            "-5" to WeightStatus.NON_POSITIVE,
            "1e-9999" to WeightStatus.NON_POSITIVE,
            " 2.5 " to WeightStatus.VALID,
        )
        val input = dictionary(*cases.mapIndexed { index, (raw, _) ->
            "word$index\tcode" + if (raw == null) "" else "\t$raw"
        }.toTypedArray())
        val actual = entries(input)
        cases.forEachIndexed { index, (raw, status) ->
            val entry = actual[index]
            assertEquals("raw $raw", raw, entry.rawWeight)
            assertEquals("status $raw", status, entry.weightStatus)
            assertEquals("weight $raw", if (status == WeightStatus.VALID) 2.5 else null, entry.weight)
            assertEquals(listOf("code"), entry.reading)
        }
        assertEquals(
            mapOf(
                WeightStatus.VALID to 1,
                WeightStatus.MISSING to 3,
                WeightStatus.NON_NUMERIC to 2,
                WeightStatus.NON_FINITE to 6,
                WeightStatus.NON_POSITIVE to 4,
            ),
            profile(input).weightStatusCounts,
        )
    }

    @Test
    fun numericGrammarMatchesPythonRatherThanJavaFloatExtensions() {
        val valid = linkedMapOf(
            "1_000.5_0" to 1000.5,
            "١٢.٥" to 12.5,
            "１２e１" to 120.0,
            "𝟙𝟚.𝟝" to 12.5,
            "+.5" to 0.5,
            "5." to 5.0,
            "1_0e+0_2" to 1000.0,
            "\u0085\u00a02.5\u2003" to 2.5,
        )
        for ((raw, expected) in valid) {
            val entry = entries(dictionary("word\tcode\t$raw")).single()
            assertEquals(raw, WeightStatus.VALID, entry.weightStatus)
            assertEquals(raw, expected, entry.weight)
        }
        for (raw in listOf("0x1.0p2", "1f", "1D", "_1", "1_", "1__0", "1_.0", "1e_2", "∞", "\u001c2")) {
            assertEquals(raw, WeightStatus.NON_NUMERIC, entries(dictionary("word\tcode\t$raw")).single().weightStatus)
        }
    }

    @Test
    fun constantWeightsIgnoreInvalidAndMissingRows() {
        val input = dictionary("a\ta\t2", "b\tb\t2.0", "c\tc\t2e0", "missing", "bad\tc\tNaN")
        val report = profile(input)
        assertEquals(1, report.distinctWeights)
        assertEquals(2.0, report.minWeight)
        assertEquals(2.0, report.maxWeight)
        assertTrue(report.constantWeights)
        val different = profile(dictionary("a\ta\t2", "b\tb\t3"))
        assertEquals(2, different.distinctWeights)
        assertEquals(2.0, different.minWeight)
        assertEquals(3.0, different.maxWeight)
        assertFalse(different.constantWeights)
    }

    @Test
    fun noValidWeightsIsNotConstantAndHasNoExtrema() {
        for (input in listOf(dictionary(), dictionary("missing", "bad\tc\tno", "zero\tc\t0"))) {
            val report = profile(input)
            assertEquals(0, report.distinctWeights)
            assertNull(report.minWeight)
            assertNull(report.maxWeight)
            assertFalse(report.constantWeights)
        }
        val empty = profile("---\n...")
        assertEquals(2, empty.totalLines)
        assertEquals(2, empty.headerLines)
        assertEquals(0, empty.preambleLines)
        assertEquals(0, empty.dataLines)
        assertEquals(WeightStatus.entries.associateWith { 0 }, empty.weightStatusCounts)
        assertTrue(empty.formatErrors.isEmpty())
        assertTrue(empty.formatErrorExamples.isEmpty())
    }

    @Test
    fun profileCountsBodyKindsWithoutCountingMalformedAsEntries() {
        val input = listOf(
            "# preamble", "", "---", "name: test", "...",
            "", " \t ", " # body comment", "valid\tva lid\t3", "no reading\t\t",
            "spaces only text", "bad\tcode\t1\textra", " \tcode\t2", "\t\t2", "bad weight\tcode\twrong",
        ).joinToString("\n")
        val report = profile(input)
        assertEquals(15, report.totalLines)
        assertEquals(2, report.preambleLines)
        assertEquals(3, report.headerLines)
        assertEquals(7, report.dataLines)
        assertEquals(4, report.entries)
        assertEquals(2, report.blankLines)
        assertEquals(1, report.commentLines)
        assertEquals(3, report.malformedLines)
        assertEquals(2, report.readingPresent)
        assertEquals(2, report.readingMissing)
        assertEquals(2, report.missingReadingAndWeight)
        assertEquals(mapOf("extra_fields" to 1, "missing_text" to 2), report.formatErrors)
        assertEquals(
            listOf(MalformedExample(12, "extra_fields"), MalformedExample(13, "missing_text"), MalformedExample(14, "missing_text")),
            report.formatErrorExamples,
        )
        assertEquals(
            mapOf(
                WeightStatus.VALID to 1,
                WeightStatus.MISSING to 2,
                WeightStatus.NON_NUMERIC to 1,
                WeightStatus.NON_FINITE to 0,
                WeightStatus.NON_POSITIVE to 0,
            ),
            report.weightStatusCounts,
        )
        assertEquals(listOf("valid", "no reading", "spaces only text", "bad weight"), entries(input).map { it.text })
    }

    @Test
    fun malformedExamplesAreBoundedAndExtraFieldsTakePrecedence() {
        val input = dictionary(*List(12) { "\tcode\t1\textra" }.toTypedArray())
        val report = profile(input)
        assertEquals(12, report.malformedLines)
        assertEquals(12, report.dataLines)
        assertEquals(0, report.entries)
        assertEquals(mapOf("extra_fields" to 12), report.formatErrors)
        assertEquals((3..12).map { MalformedExample(it, "extra_fields") }, report.formatErrorExamples)
        assertTrue(entries(input).isEmpty())
    }

    @Test
    fun nonTabRowsAreWholeTextRegardlessOfColumnsOrSpaces() {
        val rows = listOf("  你好 ni hao 100  ", "...", "---", "text # literal")
        val input = dictionary(*rows.toTypedArray(), header = "columns: [weight, text, code]")
        val actual = entries(input)
        assertEquals(rows, actual.map { it.text })
        for (entry in actual) {
            assertNull(entry.reading)
            assertNull(entry.rawCode)
            assertNull(entry.weight)
            assertNull(entry.rawWeight)
            assertEquals(WeightStatus.MISSING, entry.weightStatus)
        }
        assertEquals(4, profile(input).missingReadingAndWeight)
    }

    @Test
    fun unicodeWhitespaceIsRecognizedButNeverSplitsTextFields() {
        val input = dictionary("\u0085", "\u00a0# comment", "词\t\u0085ni\u00a0hao\u2003\t2", "词\t\u0085\t\u0085")
        val actual = entries(input)
        assertEquals(listOf("ni", "hao"), actual[0].reading)
        assertNull(actual[1].reading)
        assertEquals(WeightStatus.MISSING, actual[1].weightStatus)
        assertEquals(1, profile(input).blankLines)
        assertEquals(1, profile(input).commentLines)
        assertEquals(1, profile(input).missingReadingAndWeight)
    }

    @Test
    fun trailingNewlineDoesNotCreateAnExtraPhysicalLine() {
        val input = dictionary("word\tcode\t1")
        assertEquals(profile(input), profile("$input\n"))
        val withBlank = profile("$input\n\n")
        assertEquals(4, withBlank.totalLines)
        assertEquals(1, withBlank.blankLines)
    }

    @Test
    fun readerOwnershipAndStreamingCallbackFailuresArePreserved() {
        val input = dictionary("first\tcode\t1", "second\tcode\t2")
        val reader = TrackingReader(input)
        val failure = IllegalStateException("consumer stopped")
        val thrown = assertThrows(IllegalStateException::class.java) {
            RimeParser.forEachEntry(reader, "fixture") { entry ->
                assertEquals("first", entry.text)
                throw failure
            }
        }
        assertSame(failure, thrown)
        assertEquals(3, reader.lineReads)
        assertFalse(reader.closed)
        assertEquals("second\tcode\t2", reader.readLine())
        val profiled = TrackingReader(input)
        assertEquals(2, RimeParser.profile(profiled, "fixture").entries)
        assertFalse(profiled.closed)
        val iterated = TrackingReader(input)
        RimeParser.forEachEntry(iterated, "fixture") { }
        assertFalse(iterated.closed)
        val invalid = TrackingReader("no header")
        assertThrows(RimeSchemaException::class.java) { RimeParser.profile(invalid, "fixture") }
        assertFalse(invalid.closed)
    }

    @Test
    fun fileErrorsUseFileLabelAndInvalidUtf8IsNotReplaced() {
        val file = temporaryFolder.newFile("invalid.dict.yaml")
        file.writeText("no header", Charsets.UTF_8)
        val failure = assertThrows(RimeSchemaException::class.java) { RimeParser.profile(file) }
        assertEquals("$file:1: expected --- before dictionary metadata", failure.message)
        file.writeBytes("---\n...\n".toByteArray(Charsets.UTF_8) + byteArrayOf(0xc3.toByte(), 0x28))
        assertThrows(CharacterCodingException::class.java) { RimeParser.profile(file) }
        assertThrows(CharacterCodingException::class.java) { RimeParser.forEachEntry(file) { } }
    }

    private fun dictionary(vararg rows: String, header: String = ""): String =
        "---\n" + (if (header.isEmpty()) "" else "$header\n") + "...\n" + rows.joinToString("\n")

    private fun entries(input: String): List<RimeEntry> = buildList {
        RimeParser.forEachEntry(input.reader().buffered(), "fixture", ::add)
    }

    private fun profile(input: String): RimeProfile = RimeParser.profile(input.reader().buffered(), "fixture")

    private fun assertSchemaError(input: String, line: Int, reason: String) {
        val expected = "fixture:$line: $reason"
        val entryError = assertThrows(input, RimeSchemaException::class.java) { entries(input) }
        assertEquals(expected, entryError.message)
        val profileError = assertThrows(input, RimeSchemaException::class.java) { profile(input) }
        assertEquals(expected, profileError.message)
    }

    private class TrackingReader(input: String) : BufferedReader(StringReader(input)) {
        var closed = false
        var lineReads = 0

        override fun readLine(): String? {
            lineReads++
            return super.readLine()
        }

        override fun close() {
            closed = true
            super.close()
        }
    }
}
