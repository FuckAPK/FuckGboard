package org.lyaaz.fuckgboard.compiler

import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

data class PlainTextProfile(
    val entries: Int,
    val readingPresent: Int,
    val readingMissing: Int,
    val validWeights: Int,
    val distinctWeights: Int,
    val minWeight: Double?,
    val maxWeight: Double?,
    val constantWeights: Boolean,
    val malformedLines: Int,
)

/** Explicit delimiters take precedence; ambiguous whitespace rows are not guessed. */
object PlainTextDictParser {
    private val spaces = Regex("[\\s\\p{Z}\\u0085]+")
    private val asciiSyllable = Regex("(?:[A-Za-z]|[uU]:)+[0-5]?")

    fun forEachEntry(file: File, onEntry: (RimeEntry) -> Unit) {
        utf8Reader(file).use { forEachEntry(it, onEntry) }
    }

    /** Consumes, but does not close, the reader. Callback failures propagate unchanged. */
    fun forEachEntry(reader: BufferedReader, onEntry: (RimeEntry) -> Unit) {
        readEntries(reader, onEntry) {}
    }

    fun profile(file: File): PlainTextProfile = utf8Reader(file).use(::profile)

    /** Single pass; retains distinct valid weights, not dictionary entries. */
    fun profile(reader: BufferedReader): PlainTextProfile {
        var entries = 0
        var readingPresent = 0
        var validWeights = 0
        var malformedLines = 0
        var minWeight: Double? = null
        var maxWeight: Double? = null
        val weights = mutableSetOf<Double>()
        readEntries(
            reader,
            onEntry = { entry ->
                entries++
                if (entry.reading != null) readingPresent++
                entry.weight?.let { weight ->
                    validWeights++
                    weights.add(weight)
                    minWeight = minWeight?.let { minOf(it, weight) } ?: weight
                    maxWeight = maxWeight?.let { maxOf(it, weight) } ?: weight
                }
            },
            onMalformed = { malformedLines++ },
        )
        return PlainTextProfile(
            entries = entries,
            readingPresent = readingPresent,
            readingMissing = entries - readingPresent,
            validWeights = validWeights,
            distinctWeights = weights.size,
            minWeight = minWeight,
            maxWeight = maxWeight,
            constantWeights = weights.size == 1,
            malformedLines = malformedLines,
        )
    }

    private fun utf8Reader(file: File): BufferedReader =
        BufferedReader(InputStreamReader(file.inputStream(), Charsets.UTF_8.newDecoder()))

    private inline fun readEntries(
        reader: BufferedReader,
        onEntry: (RimeEntry) -> Unit,
        onMalformed: () -> Unit,
    ) {
        var number = 0
        while (true) {
            val raw = reader.readLine() ?: break
            number++
            val line = if (number == 1) raw.removePrefix("\uFEFF") else raw
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith('#') || trimmed.startsWith(';')) continue
            val entry = if ('\t' in line) parseTabs(line, number) else parseSpaces(trimmed, number)
            if (entry == null) onMalformed() else onEntry(entry)
        }
    }

    private fun parseTabs(line: String, number: Int): RimeEntry? {
        val fields = line.split('\t', limit = 4)
        if (fields.size !in 2..3) return null
        val codeFirst = fields[0].trimStart().startsWith('\'')
        val text = fields[if (codeFirst) 1 else 0].trim()
        if (text.isEmpty()) return null
        return entry(text, fields[if (codeFirst) 0 else 1], fields.getOrNull(2), number)
    }

    private fun parseSpaces(line: String, number: Int): RimeEntry? {
        val fields = line.split(spaces)
        if (fields[0].startsWith('\'')) {
            if (fields.size !in 2..3) return null
            return entry(fields[1], fields[0], fields.getOrNull(2), number)
        }
        // Text-only rows retain the missing reading rather than inventing one.
        if (fields.size == 1) return entry(fields[0], null, null, number)
        if ('\'' in fields[1]) {
            if (fields.size !in 2..3) return null
            return entry(fields[0], fields[1], fields.getOrNull(2), number)
        }
        val last = fields.last().toDoubleOrNull()
        val hasWeight = fields.size >= 3 && last != null && last.isFinite() && last > 0
        if (last != null && !hasWeight) return null
        val codeEnd = if (hasWeight) fields.lastIndex else fields.size
        if (!hasWeight && fields[0].none { it > '\u007f' }) return null
        if ((1 until codeEnd).any { !asciiSyllable.matches(fields[it]) }) return null
        return entry(
            fields[0],
            fields.subList(1, codeEnd).joinToString(" "),
            if (hasWeight) fields.last() else null,
            number,
        )
    }

    private fun entry(text: String, rawCode: String?, rawWeight: String?, number: Int): RimeEntry {
        val reading = rawCode?.let(PinyinNormalizer::splitAndNormalize)?.takeIf { it.isNotEmpty() }
        val parsedWeight = rawWeight?.trim()?.toDoubleOrNull()
        val status = when {
            rawWeight.isNullOrBlank() -> WeightStatus.MISSING
            parsedWeight == null -> WeightStatus.NON_NUMERIC
            !parsedWeight.isFinite() -> WeightStatus.NON_FINITE
            parsedWeight <= 0 -> WeightStatus.NON_POSITIVE
            else -> WeightStatus.VALID
        }
        return RimeEntry(
            text = text,
            reading = reading,
            weight = parsedWeight.takeIf { status == WeightStatus.VALID },
            line = number,
            weightStatus = status,
            rawWeight = rawWeight,
            rawCode = rawCode,
        )
    }
}
