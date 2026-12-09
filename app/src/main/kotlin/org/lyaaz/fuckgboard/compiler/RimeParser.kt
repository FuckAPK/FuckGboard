package org.lyaaz.fuckgboard.compiler

import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

class RimeSchemaException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

enum class WeightStatus { VALID, MISSING, NON_NUMERIC, NON_FINITE, NON_POSITIVE }

data class RimeEntry(
    val text: String,
    val reading: List<String>?,
    val weight: Double?,
    val line: Int,
    val weightStatus: WeightStatus,
    val rawWeight: String?,
    val rawCode: String?,
)

data class RimeSchema(
    val columns: List<String>,
    val metadata: Map<String, String>,
    val headerStartLine: Int,
    val headerEndLine: Int,
    val hasImportTables: Boolean = false,
)

data class MalformedExample(val line: Int, val reason: String)

data class RimeProfile(
    val schema: RimeSchema,
    val totalLines: Int,
    val preambleLines: Int,
    val headerLines: Int,
    val dataLines: Int,
    val entries: Int,
    val blankLines: Int,
    val commentLines: Int,
    val malformedLines: Int,
    val readingPresent: Int,
    val readingMissing: Int,
    val missingReadingAndWeight: Int,
    val weightStatusCounts: Map<WeightStatus, Int>,
    val formatErrors: Map<String, Int>,
    val formatErrorExamples: List<MalformedExample>,
    val distinctWeights: Int,
    val minWeight: Double?,
    val maxWeight: Double?,
    val constantWeights: Boolean,
)

/** Scalar-only Rime YAML headers and explicit tab fields; never infers readings or weights. */
object RimeParser {
    private val defaultColumns = listOf("text", "code", "weight")
    private val headerKeys = setOf("name", "version", "sort", "columns")
    // Python str.isspace()/re \s include NEL and the ASCII information separators.
    private const val SPACE = "[\\x09-\\x0d\\x1c-\\x20\\x85\\p{Zs}\\p{Zl}\\p{Zp}]"
    private val spaces = Regex("$SPACE+")
    private val headerField = Regex("([A-Za-z_][A-Za-z_0-9]*):$SPACE*(.*)", RegexOption.DOT_MATCHES_ALL)
    private val blockColumn = Regex("$SPACE+-$SPACE+(.+)", RegexOption.DOT_MATCHES_ALL)
    private val inlineColumns = Regex("\\[([^\\[\\]]*)\\]$SPACE*(?:#.*)?", RegexOption.DOT_MATCHES_ALL)
    private val singleQuoted = Regex("'((?:[^']|'')*)'$SPACE*(?:#.*)?", RegexOption.DOT_MATCHES_ALL)
    private val scalarComment = Regex("$SPACE+#")
    private val mappingValue = Regex(":$SPACE")
    private const val DIGITS = "\\p{Nd}(?:_?\\p{Nd})*"
    private val floatValue = Regex(
        "[+-]?(?:(?:$DIGITS(?:\\.(?:$DIGITS)?)?|\\.$DIGITS)(?:[eE][+-]?$DIGITS)?|(?i:inf(?:inity)?|nan))",
    )

    fun forEachEntry(file: File, onEntry: (RimeEntry) -> Unit) =
        forEachEntry(file, strictHeader = true, onEntry = onEntry)

    fun forEachEntry(file: File, strictHeader: Boolean, onEntry: (RimeEntry) -> Unit) {
        utf8Reader(file).use { forEachEntry(it, file.toString(), strictHeader, onEntry) }
    }

    /** Consumes, but does not close, the caller's reader. Callback failures propagate unchanged. */
    fun forEachEntry(reader: BufferedReader, sourceLabel: String, onEntry: (RimeEntry) -> Unit) =
        forEachEntry(reader, sourceLabel, strictHeader = true, onEntry = onEntry)

    fun forEachEntry(
        reader: BufferedReader,
        sourceLabel: String,
        strictHeader: Boolean,
        onEntry: (RimeEntry) -> Unit,
    ) {
        val lines = Lines(reader)
        val schema = readSchema(lines, sourceLabel, strictHeader)
        readBody(lines, schema, onEntry)
    }

    fun profile(file: File, strictHeader: Boolean = true): RimeProfile =
        utf8Reader(file).use { profile(it, file.toString(), strictHeader) }

    /** Single pass; retains only distinct valid weights and at most ten malformed examples. */
    fun profile(reader: BufferedReader, sourceLabel: String, strictHeader: Boolean = true): RimeProfile {
        val lines = Lines(reader)
        val schema = readSchema(lines, sourceLabel, strictHeader)
        var entries = 0
        var blankLines = 0
        var commentLines = 0
        var malformedLines = 0
        var readingPresent = 0
        var missingReadingAndWeight = 0
        val statuses = WeightStatus.entries.associateWith { 0 }.toMutableMap()
        val errors = linkedMapOf<String, Int>()
        val examples = mutableListOf<MalformedExample>()
        val weights = mutableSetOf<Double>()
        readBody(
            lines,
            schema,
            onEntry = { entry ->
                entries++
                if (entry.reading != null) readingPresent++
                statuses[entry.weightStatus] = statuses.getValue(entry.weightStatus) + 1
                if (entry.reading == null && entry.weightStatus == WeightStatus.MISSING) {
                    missingReadingAndWeight++
                }
                entry.weight?.let { weights.add(it) }
            },
            onBlank = { blankLines++ },
            onComment = { commentLines++ },
            onMalformed = { line, reason ->
                malformedLines++
                errors[reason] = (errors[reason] ?: 0) + 1
                if (examples.size < 10) examples.add(MalformedExample(line, reason))
            },
        )
        return RimeProfile(
            schema = schema,
            totalLines = lines.number,
            preambleLines = schema.headerStartLine - 1,
            headerLines = schema.headerEndLine - schema.headerStartLine + 1,
            dataLines = entries + malformedLines,
            entries = entries,
            blankLines = blankLines,
            commentLines = commentLines,
            malformedLines = malformedLines,
            readingPresent = readingPresent,
            readingMissing = entries - readingPresent,
            missingReadingAndWeight = missingReadingAndWeight,
            weightStatusCounts = statuses,
            formatErrors = errors,
            formatErrorExamples = examples,
            distinctWeights = weights.size,
            minWeight = weights.minOrNull(),
            maxWeight = weights.maxOrNull(),
            constantWeights = weights.size == 1,
        )
    }

    // The decoder reports invalid UTF-8, as Python's utf-8-sig reader does.
    private fun utf8Reader(file: File): BufferedReader =
        BufferedReader(InputStreamReader(file.inputStream(), Charsets.UTF_8.newDecoder()))

    private fun isSpace(char: Char): Boolean = char.isWhitespace() || char == '\u0085'

    private class Lines(private val reader: BufferedReader) {
        var number = 0
            private set

        fun next(): String? {
            val line = reader.readLine() ?: return null
            number++
            return if (number == 1) line.removePrefix("\uFEFF") else line
        }
    }

    private fun error(source: String, line: Int, reason: String): Nothing =
        throw RimeSchemaException("$source:$line: $reason")

    private fun readSchema(lines: Lines, source: String, strictHeader: Boolean): RimeSchema {
        var start = 0
        val metadata = linkedMapOf<String, String>()
        var columns: MutableList<String>? = null
        var collectingColumns = false
        var skippingBlock = false
        var hasImportTables = false
        while (true) {
            val line = lines.next() ?: break
            val stripped = line.trim(::isSpace)
            if (stripped.isEmpty() || stripped.startsWith('#')) continue
            if (start == 0) {
                if (stripped != "---") error(source, lines.number, "expected --- before dictionary metadata")
                start = lines.number
                continue
            }
            if (stripped == "...") {
                val selected = columns ?: defaultColumns
                if (selected.isEmpty() || selected.toSet().size != selected.size) {
                    error(source, lines.number, "columns must be nonempty and unique")
                }
                if ("text" !in selected || (strictHeader && selected.any { it !in defaultColumns })) {
                    error(source, lines.number, "supported columns are text, code, weight; text is required")
                }
                return RimeSchema(selected.toList(), metadata, start, lines.number, hasImportTables)
            }
            if (collectingColumns && isSpace(line[0])) {
                val match = blockColumn.matchEntire(line)
                    ?: error(source, lines.number, "unsupported columns list syntax")
                columns!!.add(scalar(match.groupValues[1], source, lines.number))
                continue
            }
            if (skippingBlock && isSpace(line[0])) {
                continue
            }
            collectingColumns = false
            skippingBlock = false
            val match = headerField.matchEntire(line)
            if (match == null) {
                if (strictHeader) error(source, lines.number, "unsupported dictionary header field or syntax")
                continue
            }
            val (key, value) = match.destructured
            if (key == "import_tables") hasImportTables = true
            if (key !in headerKeys) {
                if (strictHeader) {
                    error(source, lines.number, "unsupported dictionary header field or syntax")
                }
                val trimmedVal = value.trim(::isSpace)
                if (trimmedVal.isEmpty() || trimmedVal.startsWith('#')) {
                    skippingBlock = true
                }
                continue
            }
            if (key in metadata || (key == "columns" && columns != null)) {
                error(source, lines.number, "duplicate header field $key")
            }
            if (key != "columns") {
                if (strictHeader) {
                    metadata[key] = scalar(value, source, lines.number)
                } else {
                    val trimmedVal = value.trim(::isSpace)
                    if (trimmedVal.isNotEmpty() && !trimmedVal.startsWith('#')) {
                        runCatching { scalar(value, source, lines.number) }.onSuccess { metadata[key] = it }
                    }
                }
                continue
            }
            columns = mutableListOf()
            val trimmed = value.trim(::isSpace)
            if (trimmed.isEmpty() || trimmed.startsWith('#')) {
                collectingColumns = true
            } else if (trimmed.startsWith('[')) {
                val list = inlineColumns.matchEntire(trimmed)
                    ?: error(source, lines.number, "unsupported inline columns syntax")
                for (item in list.groupValues[1].split(',')) {
                    if (item.trim(::isSpace).isNotEmpty()) columns.add(scalar(item, source, lines.number))
                }
            } else {
                error(source, lines.number, "columns must be a list")
            }
        }
        error(
            source,
            lines.number,
            if (start == 0) "missing --- dictionary header" else "missing ... header terminator",
        )
    }

    private fun scalar(raw: String, source: String, line: Int): String {
        val value = raw.trim(::isSpace)
        if (value.isEmpty()) error(source, line, "empty metadata value is unsupported")
        if (value.startsWith('"')) return doubleQuoted(value, source, line)
        if (value.startsWith('\'')) {
            val match = singleQuoted.matchEntire(value)
                ?: error(source, line, "unsupported quoted metadata value")
            return match.groupValues[1].replace("''", "'")
        }
        val comment = scalarComment.find(value)
        val plain = (if (comment == null) value else value.substring(0, comment.range.first)).trimEnd(::isSpace)
        if (plain[0] in "[{&*!|>" || mappingValue.containsMatchIn(plain)) {
            error(source, line, "only scalar header metadata is supported")
        }
        return plain
    }

    /** JSON string syntax, including \u escapes; not YAML's wider escape vocabulary. */
    private fun doubleQuoted(value: String, source: String, line: Int): String {
        fun invalid(): Nothing = error(source, line, "unsupported quoted metadata value")
        val result = StringBuilder()
        var index = 1
        while (index < value.length) {
            val char = value[index++]
            when {
                char == '"' -> {
                    val tail = value.substring(index).trimStart(::isSpace)
                    if (tail.isNotEmpty() && !tail.startsWith('#')) invalid()
                    return result.toString()
                }
                char == '\\' -> {
                    if (index == value.length) invalid()
                    when (val escaped = value[index++]) {
                        '"', '\\', '/' -> result.append(escaped)
                        'b' -> result.append('\b')
                        'f' -> result.append('\u000c')
                        'n' -> result.append('\n')
                        'r' -> result.append('\r')
                        't' -> result.append('\t')
                        'u' -> {
                            if (index + 4 > value.length) invalid()
                            var code = 0
                            repeat(4) {
                                val digit = value[index++].digitToIntOrNull(16) ?: invalid()
                                // JSON escapes require ASCII hexadecimal digits.
                                if (value[index - 1] !in "0123456789abcdefABCDEF") invalid()
                                code = code * 16 + digit
                            }
                            result.append(code.toChar())
                        }
                        else -> invalid()
                    }
                }
                char < ' ' -> invalid()
                else -> result.append(char)
            }
        }
        invalid()
    }

    private inline fun readBody(
        lines: Lines,
        schema: RimeSchema,
        onEntry: (RimeEntry) -> Unit,
        onBlank: () -> Unit = {},
        onComment: () -> Unit = {},
        onMalformed: (Int, String) -> Unit = { _, _ -> },
    ) {
        val textIndex = schema.columns.indexOf("text")
        val codeIndex = schema.columns.indexOf("code")
        val weightIndex = schema.columns.indexOf("weight")
        while (true) {
            val line = lines.next() ?: break
            if (line.all(::isSpace)) {
                onBlank()
                continue
            }
            if (line.trimStart(::isSpace).startsWith('#')) {
                onComment()
                continue
            }
            if ('\t' !in line) {
                onEntry(RimeEntry(line, null, null, lines.number, WeightStatus.MISSING, null, null))
                continue
            }
            val fields = line.split('\t')
            if (fields.size > schema.columns.size) {
                onMalformed(lines.number, "extra_fields")
                continue
            }
            if (textIndex >= fields.size || fields[textIndex].all(::isSpace)) {
                onMalformed(lines.number, "missing_text")
                continue
            }
            val rawCode = fields.getOrNull(codeIndex)
            val reading = rawCode?.trim(::isSpace)?.takeIf { it.isNotEmpty() }?.split(spaces)
            val rawWeight = fields.getOrNull(weightIndex)
            var weight: Double? = null
            val status = if (rawWeight == null || rawWeight.all(::isSpace)) {
                WeightStatus.MISSING
            } else {
                val parsed = parseWeight(rawWeight)
                when {
                    parsed == null -> WeightStatus.NON_NUMERIC
                    !parsed.isFinite() -> WeightStatus.NON_FINITE
                    parsed <= 0 -> WeightStatus.NON_POSITIVE
                    else -> {
                        weight = parsed
                        WeightStatus.VALID
                    }
                }
            }
            onEntry(RimeEntry(fields[textIndex], reading, weight, lines.number, status, rawWeight, rawCode))
        }
    }

    private fun parseWeight(raw: String): Double? {
        // Python float accepts decimal Unicode digits and underscores, but not JVM hex/suffix syntax.
        val value = raw.trim { isSpace(it) && it !in '\u001c'..'\u001f' }
        if (!floatValue.matches(value)) return null
        when (value.removePrefix("+").removePrefix("-").lowercase()) {
            "nan" -> return Double.NaN
            "inf", "infinity" -> return if (value.startsWith('-')) Double.NEGATIVE_INFINITY else Double.POSITIVE_INFINITY
        }
        if (value.none { it == '_' || it > '\u007f' }) return value.toDouble()
        val normalized = buildString(value.length) {
            var index = 0
            while (index < value.length) {
                val code = value.codePointAt(index)
                if (code != '_'.code) {
                    val digit = Character.digit(code, 10)
                    if (digit >= 0) append(('0'.code + digit).toChar()) else appendCodePoint(code)
                }
                index += Character.charCount(code)
            }
        }
        return normalized.toDouble()
    }
}
