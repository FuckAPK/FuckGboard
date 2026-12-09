package org.lyaaz.fuckgboard.compiler

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ScelParserTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun recognizesBothVersionsWithoutDependingOnFileName() {
        for (version in listOf(0x44, 0x45)) {
            val file = temporaryFolder.newFile("dictionary-$version.bin")
            file.writeBytes(dictionary(version = version))
            assertTrue(ScelParser.isScel(file))
            assertEquals(emptyList<ScelEntry>(), entries(file.readBytes()))
        }
        assertFalse(ScelParser.isScel(temporaryFolder.root))
    }

    @Test
    fun decodesChineseHeaderFieldsAndStopsAtUtf16Terminators() {
        val bytes = dictionary()
        // Nonzero bytes after a terminator must not leak into the decoded title.
        putUtf16(bytes, 0x130 + (HEADER.title.length + 1) * 2, "忽略")
        assertEquals(HEADER, ScelParser.readHeader(bytes))
        assertEquals(HEADER, ScelParser.profile(bytes).header)
    }

    @Test
    fun emitsHomophonesAndMultisyllableReadingsInFileOrder() {
        val bytes = dictionary(
            Group(listOf(0), listOf(Word("你", 12), Word("泥", 34))),
            Group(listOf(0, 7), listOf(Word("你好", 56))),
        )
        assertEquals(
            listOf(
                ScelEntry("你", listOf("ni"), 12.0, 0),
                ScelEntry("泥", listOf("ni"), 34.0, 1),
                ScelEntry("你好", listOf("ni", "hao"), 56.0, 2),
            ),
            entries(bytes),
        )
        assertEquals(ScelProfile(HEADER, 3, 3, 3, 3, 12.0, 56.0, false), ScelParser.profile(bytes))
    }

    @Test
    fun normalizesUmlautAndColonAndTrimsAndLowercasesPinyin() {
        val bytes = dictionary(
            Group(listOf(2, 3, 4), listOf(Word("女绿吕"))),
            pinyin = listOf(2 to "  NÜ ", 3 to " LU: ", 4 to "Lü"),
        )
        assertEquals(listOf("nv", "lv", "lv"), entries(bytes).single().reading)
    }

    @Test
    fun extractsUnsignedWeightsAndSkipsExtensionPayloads() {
        val bytes = dictionary(
            Group(
                listOf(0),
                listOf(
                    Word("最大", 65535, byteArrayOf(0x12, 0x34, 0x56)),
                    Word("零", 0),
                    Word("空"),
                    Word("短", tail = byteArrayOf(0x7F)),
                    Word("尾", 1),
                ),
            ),
        )
        val parsed = entries(bytes)
        assertEquals(listOf(65535.0, null, null, null, 1.0), parsed.map { it.weight })
        assertEquals(listOf("最大", "零", "空", "短", "尾"), parsed.map { it.text })
        assertEquals(ScelProfile(HEADER, 5, 5, 2, 2, 1.0, 65535.0, false), ScelParser.profile(bytes))
    }

    @Test
    fun detectsConstantValidWeightsWithoutTreatingMissingWeightsAsZero() {
        val bytes = dictionary(Group(listOf(0), listOf(Word("甲", 42), Word("乙", 42), Word("丙", 0))))
        assertEquals(ScelProfile(HEADER, 3, 3, 2, 1, 42.0, 42.0, true), ScelParser.profile(bytes))
    }

    @Test
    fun emptyAndUnweightedDictionariesHaveNoWeightRange() {
        assertEquals(ScelProfile(HEADER, 0, 0, 0, 0, null, null, false), ScelParser.profile(dictionary()))
        val bytes = dictionary(Group(emptyList(), listOf(Word("无注音"))))
        assertEquals(ScelProfile(HEADER, 1, 0, 0, 0, null, null, false), ScelParser.profile(bytes))
        assertNull(entries(bytes).single().weight)
    }

    @Test
    fun fileOverloadsMatchByteArrayParsingAndProfiling() {
        val bytes = dictionary(Group(listOf(0, 7), listOf(Word("你好", 123))))
        val file = temporaryFolder.newFile("words.scel")
        file.writeBytes(bytes)
        val parsed = mutableListOf<ScelEntry>()
        ScelParser.forEachEntry(file, parsed::add)
        assertEquals(entries(bytes), parsed)
        assertEquals(ScelParser.profile(bytes), ScelParser.profile(file))
    }

    @Test
    fun rejectsEveryCorruptMagicOrVersionByte() {
        val file = temporaryFolder.newFile("bad-magic.scel")
        for (offset in 0 until 8) {
            val bytes = dictionary()
            bytes[offset] = 0x7F
            file.writeBytes(bytes)
            assertFalse("signature byte $offset", ScelParser.isScel(file))
            assertMalformed(bytes)
            assertThrows(IllegalArgumentException::class.java) { ScelParser.readHeader(bytes) }
        }
    }

    @Test
    fun rejectsShortHeadersAndEveryPartialWordGroup() {
        val file = temporaryFolder.newFile("truncated.scel")
        val bytes = dictionary(Group(listOf(0), listOf(Word("你", 12, byteArrayOf(1, 2, 3)))))
        for (size in listOf(0, 3, 7, 0x130, 0x1540, WORDS_START - 1)) {
            val truncated = bytes.copyOf(size)
            file.writeBytes(truncated)
            assertFalse("length $size", ScelParser.isScel(file))
            assertMalformed(truncated)
            assertThrows(IllegalArgumentException::class.java) { ScelParser.readHeader(truncated) }
        }
        for (size in WORDS_START + 1 until bytes.size) {
            assertMalformed(bytes.copyOf(size))
        }
        file.writeBytes(bytes.copyOf(bytes.size - 1))
        assertThrows(IllegalArgumentException::class.java) { ScelParser.forEachEntry(file) {} }
        assertThrows(IllegalArgumentException::class.java) { ScelParser.profile(file) }
    }

    @Test
    fun rejectsBadPinyinTableHeader() {
        for (offset in 0x1540 until 0x1544) {
            val bytes = dictionary()
            bytes[offset] = (bytes[offset].toInt() xor 0x01).toByte()
            assertMalformed(bytes)
        }
    }

    @Test
    fun rejectsOddOrOutOfBoundsLengthsAndUnknownPinyinIndices() {
        val valid = dictionary(Group(listOf(0), listOf(Word("你", 12))))
        val mutations = listOf(
            0x1546 to 3, // Odd pinyin UTF-16LE length.
            0x1546 to 0xFFFE, // Pinyin string crosses the fixed table boundary.
            WORDS_START + 2 to 1, // Odd pinyin index array length.
            WORDS_START + 2 to 0xFFFE, // Truncated pinyin index array.
            WORDS_START + 4 to 99, // Unknown pinyin index.
            WORDS_START + 6 to 1, // Odd word UTF-16LE length.
            WORDS_START + 6 to 0xFFFE, // Truncated word text.
            WORDS_START + 10 to 0xFFFF, // Truncated extension.
        )
        for ((offset, value) in mutations) {
            val bytes = valid.copyOf()
            putU16(bytes, offset, value)
            assertMalformed(bytes)
        }
    }

    @Test
    fun rejectsMalformedUtf16RatherThanReplacingIt() {
        val valid = dictionary(Group(listOf(0), listOf(Word("你", 12))))
        for (offset in listOf(0x130, 0x1548, WORDS_START + 8)) {
            val bytes = valid.copyOf()
            putU16(bytes, offset, 0xD800) // Unpaired high surrogate.
            if (offset == 0x130) {
                assertThrows(IllegalArgumentException::class.java) { ScelParser.readHeader(bytes) }
                assertThrows(IllegalArgumentException::class.java) { ScelParser.profile(bytes) }
            } else {
                assertMalformed(bytes)
            }
        }
    }

    @Test
    fun callbackFailuresPropagateUnchanged() {
        val failure = IllegalStateException("consumer failure")
        val bytes = dictionary(Group(listOf(0), listOf(Word("你"))))
        val thrown = assertThrows(IllegalStateException::class.java) {
            ScelParser.forEachEntry(bytes) { throw failure }
        }
        assertTrue(thrown === failure)
    }

    private fun entries(bytes: ByteArray): List<ScelEntry> = buildList {
        ScelParser.forEachEntry(bytes, ::add)
    }

    private fun assertMalformed(bytes: ByteArray) {
        assertThrows(IllegalArgumentException::class.java) { ScelParser.forEachEntry(bytes) {} }
        assertThrows(IllegalArgumentException::class.java) { ScelParser.profile(bytes) }
    }

    private data class Word(val text: String, val weight: Int? = null, val tail: ByteArray = byteArrayOf())

    private data class Group(val reading: List<Int>, val words: List<Word>)

    private fun dictionary(
        vararg groups: Group,
        version: Int = 0x44,
        pinyin: List<Pair<Int, String>> = listOf(0 to "ni", 7 to "hao"),
    ): ByteArray {
        val prefix = ByteArray(WORDS_START)
        byteArrayOf(0x40, 0x15, 0, 0, version.toByte(), 0x43, 0x53, 1).copyInto(prefix)
        putUtf16(prefix, 0x130, HEADER.title)
        putUtf16(prefix, 0x338, HEADER.category)
        putUtf16(prefix, 0x540, HEADER.description)
        putUtf16(prefix, 0xD40, HEADER.examples)
        byteArrayOf(0x9D.toByte(), 0x01, 0, 0).copyInto(prefix, 0x1540)
        var offset = 0x1544
        for ((index, text) in pinyin) {
            val encoded = text.toByteArray(Charsets.UTF_16LE)
            putU16(prefix, offset, index)
            putU16(prefix, offset + 2, encoded.size)
            encoded.copyInto(prefix, offset + 4)
            offset += 4 + encoded.size
        }
        return ByteArrayOutputStream().apply {
            write(prefix)
            for (group in groups) {
                writeU16(group.words.size)
                writeU16(group.reading.size * 2)
                group.reading.forEach { writeU16(it) }
                for (word in group.words) {
                    val encoded = word.text.toByteArray(Charsets.UTF_16LE)
                    writeU16(encoded.size)
                    write(encoded)
                    writeU16((if (word.weight == null) 0 else 2) + word.tail.size)
                    word.weight?.let { writeU16(it) }
                    write(word.tail)
                }
            }
        }.toByteArray()
    }

    private fun putUtf16(bytes: ByteArray, offset: Int, text: String) {
        text.toByteArray(Charsets.UTF_16LE).copyInto(bytes, offset)
    }

    private fun putU16(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = value.toByte()
        bytes[offset + 1] = (value ushr 8).toByte()
    }

    private fun ByteArrayOutputStream.writeU16(value: Int) {
        write(value and 0xFF)
        write((value ushr 8) and 0xFF)
    }

    private companion object {
        const val WORDS_START = 0x2628
        val HEADER = ScelHeader("中文词库Ā", "语言分类", "中文词库描述", "你好，世界")
    }
}
