package org.lyaaz.fuckgboard.compiler

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

data class ScelHeader(val title: String, val category: String, val description: String, val examples: String)

data class ScelEntry(val text: String, val reading: List<String>, val weight: Double?, val index: Int)

data class ScelProfile(
    val header: ScelHeader,
    val entries: Int,
    val readingPresent: Int,
    val validWeights: Int,
    val distinctWeights: Int,
    val minWeight: Double?,
    val maxWeight: Double?,
    val constantWeights: Boolean,
)

object ScelParser {
    private const val PINYIN_START = 0x1540
    private const val WORDS_START = 0x2628

    fun isScel(file: File): Boolean {
        if (!file.isFile || file.length() < WORDS_START) return false
        return file.inputStream().use { input ->
            val signature = ByteArray(8)
            var offset = 0
            while (offset < signature.size) {
                val count = input.read(signature, offset, signature.size - offset)
                if (count < 0) return@use false
                offset += count
            }
            hasSignature(signature)
        }
    }

    fun readHeader(bytes: ByteArray): ScelHeader {
        validate(bytes)
        return ScelHeader(
            title = headerString(bytes, 0x130, 0x338),
            category = headerString(bytes, 0x338, 0x540),
            description = headerString(bytes, 0x540, 0xD40),
            examples = headerString(bytes, 0xD40, PINYIN_START),
        )
    }

    fun forEachEntry(file: File, onEntry: (ScelEntry) -> Unit) = forEachEntry(file.readBytes(), onEntry)

    /** Emits words in file order with zero-based indices; callback failures propagate unchanged. */
    fun forEachEntry(bytes: ByteArray, onEntry: (ScelEntry) -> Unit) {
        validate(bytes)
        val pinyin = readPinyin(bytes)
        val cursor = Cursor(bytes, WORDS_START, bytes.size)
        var index = 0
        while (cursor.remaining > 0) {
            val sameCount = cursor.u16()
            val pyByteLen = cursor.u16()
            require(pyByteLen % 2 == 0) { "Odd pinyin index byte length at ${cursor.offset}" }
            cursor.requireBytes(pyByteLen)
            val reading = List(pyByteLen / 2) {
                val pyIndex = cursor.u16()
                requireNotNull(pinyin[pyIndex]) { "Unknown pinyin index $pyIndex at ${cursor.offset - 2}" }
            }
            repeat(sameCount) {
                val text = cursor.utf16(cursor.u16())
                val extLen = cursor.u16()
                cursor.requireBytes(extLen)
                val weight = if (extLen >= 2) {
                    cursor.u16().takeIf { it > 0 }?.toDouble().also { cursor.skip(extLen - 2) }
                } else {
                    cursor.skip(extLen)
                    null
                }
                onEntry(ScelEntry(text, reading, weight, index++))
            }
        }
    }

    fun profile(file: File): ScelProfile = profile(file.readBytes())

    fun profile(bytes: ByteArray): ScelProfile {
        val header = readHeader(bytes)
        var entries = 0
        var readingPresent = 0
        var validWeights = 0
        val weights = mutableSetOf<Double>()
        forEachEntry(bytes) { entry ->
            entries++
            if (entry.reading.isNotEmpty()) readingPresent++
            entry.weight?.let {
                validWeights++
                weights.add(it)
            }
        }
        return ScelProfile(
            header = header,
            entries = entries,
            readingPresent = readingPresent,
            validWeights = validWeights,
            distinctWeights = weights.size,
            minWeight = weights.minOrNull(),
            maxWeight = weights.maxOrNull(),
            constantWeights = weights.size == 1,
        )
    }

    private fun hasSignature(bytes: ByteArray): Boolean =
        bytes.size >= 8 &&
            bytes[0] == 0x40.toByte() && bytes[1] == 0x15.toByte() &&
            bytes[2] == 0.toByte() && bytes[3] == 0.toByte() &&
            (bytes[4] == 0x44.toByte() || bytes[4] == 0x45.toByte()) &&
            bytes[5] == 0x43.toByte() && bytes[6] == 0x53.toByte() && bytes[7] == 1.toByte()

    private fun validate(bytes: ByteArray) {
        require(bytes.size >= WORDS_START) { "Truncated SCEL header or pinyin table" }
        require(hasSignature(bytes)) { "Invalid SCEL magic or version" }
    }

    private fun headerString(bytes: ByteArray, start: Int, end: Int): String {
        var terminator = start
        while (terminator < end && (bytes[terminator] != 0.toByte() || bytes[terminator + 1] != 0.toByte())) {
            terminator += 2
        }
        return Cursor(bytes, start, end).utf16(terminator - start)
    }

    private fun readPinyin(bytes: ByteArray): Map<Int, String> {
        val cursor = Cursor(bytes, PINYIN_START, WORDS_START)
        require(cursor.u16() == 0x019D && cursor.u16() == 0) { "Invalid SCEL pinyin table header" }
        val pinyin = mutableMapOf<Int, String>()
        while (cursor.remaining > 0) {
            val pyIndex = cursor.u16()
            val byteLen = cursor.u16()
            // The fixed-size table is zero-padded, not a series of empty entries for index zero.
            if (pyIndex == 0 && byteLen == 0) {
                while (cursor.remaining > 0) {
                    require(cursor.u16() == 0) { "Nonzero data after SCEL pinyin table padding" }
                }
                break
            }
            val syllable = cursor.utf16(byteLen).lowercase().trim().replace("u:", "v").replace('ü', 'v')
            require(syllable.isNotEmpty()) { "Empty pinyin syllable for index $pyIndex" }
            require(pinyin.put(pyIndex, syllable) == null) { "Duplicate pinyin index $pyIndex" }
        }
        return pinyin
    }

    private class Cursor(private val bytes: ByteArray, var offset: Int, private val end: Int) {
        val remaining: Int get() = end - offset

        fun requireBytes(count: Int) {
            require(count >= 0 && count <= remaining) { "Truncated SCEL data at $offset: need $count bytes" }
        }

        fun u16(): Int {
            requireBytes(2)
            val value = (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
            offset += 2
            return value
        }

        fun skip(count: Int) {
            requireBytes(count)
            offset += count
        }

        fun utf16(byteLen: Int): String {
            require(byteLen % 2 == 0) { "Odd UTF-16LE byte length at $offset" }
            requireBytes(byteLen)
            val text = try {
                Charsets.UTF_16LE.newDecoder().decode(ByteBuffer.wrap(bytes, offset, byteLen)).toString()
            } catch (error: CharacterCodingException) {
                throw IllegalArgumentException("Invalid UTF-16LE at $offset", error)
            }
            offset += byteLen
            return text
        }
    }
}
