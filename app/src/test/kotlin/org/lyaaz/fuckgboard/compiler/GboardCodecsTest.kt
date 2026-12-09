package org.lyaaz.fuckgboard.compiler

import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.align8
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.encodePacked
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.putU32
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.putU64
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.readPacked
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.readPackedInts
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.u32
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.u64

class GboardCodecsTest {
    @Test
    fun crcKnownValuesAndExactUtf8() {
        assertArrayEquals(hex("189f"), GboardWordMetadata.crc16(""))
        assertArrayEquals(hex("104b"), GboardWordMetadata.crc16("发布日期"))
        val texts = listOf("Gboard", "发布日期", "\u0000", "é", "e\u0301", "𠮷😀", "a\u0000b")
        for (text in texts) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            assertArrayEquals(referenceCrc(bytes), GboardWordMetadata.crc16(text))
            assertArrayEquals(GboardWordMetadata.crc16(bytes), GboardWordMetadata.crc16(text))
        }
        assertNotEquals(
            GboardWordMetadata.crc16("é").toList(),
            GboardWordMetadata.crc16("e\u0301").toList(),
        )
        assertNotEquals(
            GboardWordMetadata.crc16("Gboard").toList(),
            GboardWordMetadata.crc16("Gboard\u0000").toList(),
        )
    }

    @Test
    fun crcLookupMatchesIndependentBitwiseImplementation() {
        for (value in 0..255) {
            val bytes = byteArrayOf(value.toByte())
            assertArrayEquals(referenceCrc(bytes), GboardWordMetadata.crc16(bytes))
        }
        val random = Random(2026)
        for (size in listOf(0, 1, 2, 255, 256, 513, 4096)) {
            val bytes = random.nextBytes(size)
            assertArrayEquals(referenceCrc(bytes), GboardWordMetadata.crc16(bytes))
        }
    }

    @Test
    fun bitVectorMatchesCanonicalSmallFixture() {
        val expected = hex(
            "0800000000000000 0500000000000000 03000000 02000000 " +
                "1800000000000000 00000000 02010101 02040800 02000000 00000000 00000000 " +
                "0800000000000000 01000000 03000000 " +
                "0800000000000000 00000000 03000000",
        )
        val bits = byteArrayOf(1, 0, 1)
        assertArrayEquals(expected, GboardBitVector.encode(bits, true, true))
        val decoded = GboardBitVector.decode(expected)
        assertArrayEquals(bits, decoded.bits)
        assertTrue(decoded.enableSelect0)
        assertTrue(decoded.enableSelect1)
        val empty = ByteArray(56)
        putU64(empty, 16, 12)
        assertArrayEquals(empty, GboardBitVector.encode(byteArrayOf()))
        assertArrayEquals(byteArrayOf(), GboardBitVector.decode(empty).bits)
    }

    @Test
    fun bitVectorRoundTripsBoundariesPatternsAndAllSelectModes() {
        val random = Random(512)
        val sizes = listOf(0, 1, 7, 8, 9, 63, 64, 65, 127, 511, 512, 513, 1024, 1025, 2049)
        for (size in sizes) {
            val patterns = listOf(
                ByteArray(size),
                ByteArray(size) { 1 },
                ByteArray(size) { (it % 2).toByte() },
                ByteArray(size) { random.nextInt(2).toByte() },
            )
            for (bits in patterns) {
                for (select0 in listOf(false, true)) {
                    for (select1 in listOf(false, true)) {
                        val encoded = GboardBitVector.encode(bits, select0, select1)
                        assertEquals(0, encoded.size % 8)
                        val decoded = GboardBitVector.decode(encoded)
                        assertArrayEquals(bits, decoded.bits)
                        assertEquals(select0, decoded.enableSelect0)
                        assertEquals(select1, decoded.enableSelect1)
                        assertArrayEquals(encoded, GboardBitVector.encode(decoded.bits, select0, select1))
                    }
                }
            }
        }
    }

    @Test
    fun bitVectorSamplesEvery512OccurrencesAndTerminatesWithBitSize() {
        val bits = ByteArray(2051) { (it % 2).toByte() }
        val encoded = GboardBitVector.encode(bits, true, true)
        val layout = vectors(encoded)
        assertArrayEquals(longArrayOf(0, 1024, 2048, 2051), uints(encoded, layout[2]))
        assertArrayEquals(longArrayOf(1, 1025, 2049, 2051), uints(encoded, layout[3]))
        assertArrayEquals(bits, GboardBitVector.decode(encoded).bits)
    }

    @Test
    fun bitVectorRanksIncludeFullAndPartial512BitBlocks() {
        val encoded = GboardBitVector.encode(ByteArray(513) { 1 })
        val ranks = vectors(encoded)[1]
        assertArrayEquals(
            longArrayOf(0, 0x80604040L, 0x07030140L, 512, 0x00808081, 0x00040201, 513, 0, 0),
            uints(encoded, ranks),
        )
    }

    @Test
    fun bitVectorSliceUsesLocalAlignmentAndIgnoresOutsideBytes() {
        val bits = ByteArray(1027) { (it % 3 / 2).toByte() }
        val encoded = GboardBitVector.encode(bits, true, false)
        val wrapped = ByteArray(3) { -1 } + encoded + byteArrayOf(42)
        val decoded = GboardBitVector.decode(wrapped, 3, encoded.size)
        assertArrayEquals(bits, decoded.bits)
        assertTrue(decoded.enableSelect0)
        assertFalse(decoded.enableSelect1)
        assertArrayEquals(bits, GboardBitVector.decode(byteArrayOf(42) + encoded, 1).bits)
        rejects { GboardBitVector.decode(wrapped, 3) }
        rejects { GboardBitVector.decode(wrapped, 3, encoded.size - 1) }
    }

    @Test
    fun bitVectorRejectsNonBitsAndInvalidSlices() {
        for (invalid in listOf(-128, -1, 2, 127)) {
            rejects { GboardBitVector.encode(byteArrayOf(0, invalid.toByte(), 1)) }
        }
        val data = GboardBitVector.encode(byteArrayOf())
        rejects { GboardBitVector.decode(data, -1) }
        rejects { GboardBitVector.decode(data, data.size + 1) }
        rejects { GboardBitVector.decode(data, 0, -1) }
        rejects { GboardBitVector.decode(data, 1, data.size) }
        rejects { GboardBitVector.decode(data, Int.MAX_VALUE, Int.MAX_VALUE) }
        rejects { GboardBitVector.decode(data, Int.MIN_VALUE) }
    }

    @Test
    fun bitVectorRejectsEveryTruncationAndTrailingBytes() {
        for (bits in listOf(byteArrayOf(), ByteArray(2051) { (it % 2).toByte() })) {
            val encoded = GboardBitVector.encode(bits, true, true)
            for (length in encoded.indices) {
                rejects { GboardBitVector.decode(encoded, 0, length) }
            }
            rejects { GboardBitVector.decode(encoded + byteArrayOf(0)) }
        }
    }

    @Test
    fun bitVectorRejectsInvalidVectorLengthsAndMissingRankIndexes() {
        val encoded = GboardBitVector.encode(ByteArray(513) { 1 }, true, true)
        for (vector in vectors(encoded)) {
            for (length in listOf(1L, -1L, Long.MAX_VALUE, 0x100000000L)) {
                val corrupt = encoded.copyOf()
                putU64(corrupt, vector.header, length)
                rejects { GboardBitVector.decode(corrupt) }
            }
        }
        val rankless = BinaryPrimitives.vectorBytes(byteArrayOf()) + ByteArray(8) +
            BinaryPrimitives.vectorBytes(byteArrayOf()) + BinaryPrimitives.vectorBytes(byteArrayOf()) +
            BinaryPrimitives.vectorBytes(byteArrayOf())
        rejects { GboardBitVector.decode(rankless) }
    }

    @Test
    fun bitVectorRejectsIncorrectSizesAndOneCounts() {
        val encoded = GboardBitVector.encode(byteArrayOf(1, 0, 1))
        val metadata = vectors(encoded)[0].start + vectors(encoded)[0].length
        for ((field, value) in listOf(0 to 65L, 0 to 0xFFFFFFFFL, 4 to 4L, 4 to 1L)) {
            val corrupt = encoded.copyOf()
            putU32(corrupt, metadata + field, value)
            rejects { GboardBitVector.decode(corrupt) }
        }
    }

    @Test
    fun bitVectorRejectsUnusedBitsAndBytes() {
        val encoded = GboardBitVector.encode(byteArrayOf(1, 0, 1))
        for (index in 8..15) {
            val corrupt = encoded.copyOf()
            corrupt[index] = (corrupt[index].toInt() or 0x80).toByte()
            rejects { GboardBitVector.decode(corrupt) }
        }
    }

    @Test
    fun bitVectorRejectsEveryRankAndSelectFieldCorruption() {
        val encoded = GboardBitVector.encode(ByteArray(2051) { (it % 2).toByte() }, true, true)
        for (vector in vectors(encoded).drop(1)) {
            for (offset in vector.start until vector.start + vector.length step 4) {
                val corrupt = encoded.copyOf()
                corrupt[offset] = (corrupt[offset].toInt() xor 1).toByte()
                rejects { GboardBitVector.decode(corrupt) }
            }
        }
    }

    @Test
    fun bitVectorRejectsEveryNonzeroAlignmentByte() {
        val encoded = GboardBitVector.encode(byteArrayOf(), true, true)
        for (vector in vectors(encoded)) {
            for (offset in vector.start + vector.length until vector.start + align8(vector.length)) {
                val corrupt = encoded.copyOf()
                corrupt[offset] = 1
                rejects { GboardBitVector.decode(corrupt) }
            }
        }
    }

    @Test
    fun packedArraysMatchLittleEndianFixtures() {
        val expected = hex("09000000 01000000 cd01000000000000")
        val values = intArrayOf(1, 0, 1, 1, 0, 0, 1, 1, 1)
        assertArrayEquals(expected, encodePacked(values, 1))
        assertArrayEquals(values, readPackedInts(expected).values)
        val wide = hex("03000000 09000000 ff01040400000000")
        assertArrayEquals(wide, encodePacked(longArrayOf(511, 0, 257), 9))
        assertArrayEquals(longArrayOf(511, 0, 257), readPacked(wide).values)
    }

    @Test
    fun packedRoundTripsRequestedWidthsAndEverySupportedWidth() {
        val random = Random(19)
        val widths = (listOf(1, 9, 19, 26) + (0..32)).distinct()
        for (width in widths) {
            val mask = (1L shl width) - 1
            for (size in listOf(0, 1, 2, 7, 8, 9, 63, 64, 65, 513)) {
                val values = LongArray(size) {
                    when (it % 4) {
                        0 -> 0
                        1 -> mask
                        else -> random.nextLong() and mask
                    }
                }
                val encoded = encodePacked(values, width)
                val decoded = readPacked(encoded)
                val ints = IntArray(size) { values[it].toInt() }
                assertEquals(width, decoded.width)
                assertEquals(encoded.size, decoded.endOffset)
                assertEquals(0, encoded.size % 8)
                assertArrayEquals(values, decoded.values)
                assertArrayEquals(ints, readPackedInts(encoded).values)
                assertArrayEquals(encoded, encodePacked(ints, width))
            }
        }
    }

    @Test
    fun packedWidth32RetainsUnsignedValuesAndIntBitPatterns() {
        val ints = intArrayOf(-1, Int.MIN_VALUE, Int.MAX_VALUE, 0)
        val expected = hex("04000000 20000000 ffffffff 00000080 ffffff7f 00000000")
        assertArrayEquals(expected, encodePacked(ints, 32))
        assertArrayEquals(longArrayOf(0xFFFFFFFFL, 0x80000000L, 0x7FFFFFFF, 0), readPacked(expected).values)
        assertArrayEquals(ints, readPackedInts(expected).values)
    }

    @Test
    fun packedOffsetsAllowFollowingRecordsAndUnalignedPrefixes() {
        val first = encodePacked(longArrayOf(1, 511, 3), 9)
        val second = encodePacked(longArrayOf(7, 1, 0x3FFFFFF), 26)
        val data = byteArrayOf(-1, -1, -1) + first + second + byteArrayOf(42)
        val decoded = readPacked(data, 3)
        assertEquals(3 + first.size, decoded.endOffset)
        val next = readPackedInts(data, decoded.endOffset)
        assertEquals(26, next.width)
        assertEquals(3 + first.size + second.size, next.endOffset)
        assertArrayEquals(intArrayOf(7, 1, 0x3FFFFFF), next.values)
    }

    @Test
    fun packedZeroWidthStoresCountWithoutPayload() {
        val encoded = encodePacked(LongArray(17), 0)
        assertArrayEquals(hex("11000000 00000000"), encoded)
        assertArrayEquals(LongArray(17), readPacked(encoded).values)
        assertArrayEquals(IntArray(17), readPackedInts(encoded).values)
    }

    @Test
    fun packedDecoderIgnoresUnusedBitsAndPaddingLikePython() {
        val encoded = encodePacked(longArrayOf(1), 1)
        for (i in 8 until encoded.size) encoded[i] = -1
        assertArrayEquals(longArrayOf(1), readPacked(encoded).values)
    }

    @Test
    fun packedRejectsInvalidWidthsAndOutOfRangeValues() {
        for (width in listOf(-1, 33, 64, Int.MAX_VALUE)) {
            rejects { encodePacked(longArrayOf(), width) }
        }
        for (width in 0..32) {
            rejects { encodePacked(longArrayOf(-1), width) }
            rejects { encodePacked(longArrayOf(1L shl width), width) }
        }
        for (width in 0..31) rejects { encodePacked(intArrayOf(-1), width) }
        rejects { encodePacked(longArrayOf(Long.MAX_VALUE), 32) }
    }

    @Test
    fun packedRejectsTruncationMalformedHeadersAndOffsets() {
        val encoded = encodePacked(LongArray(33) { it.toLong() }, 19)
        for (size in encoded.indices) {
            val truncated = encoded.copyOf(size)
            rejects { readPacked(truncated) }
            rejects { readPackedInts(truncated) }
        }
        for ((offset, value) in listOf(4 to 33L, 4 to 0xFFFFFFFFL, 0 to 0xFFFFFFFFL, 0 to 0x7FFFFFFFL)) {
            val corrupt = encoded.copyOf()
            putU32(corrupt, offset, value)
            rejects { readPacked(corrupt) }
        }
        for (offset in listOf(-1, encoded.size, encoded.size + 1, Int.MAX_VALUE)) {
            rejects { readPacked(encoded, offset) }
            rejects { readPackedInts(encoded, offset) }
        }
    }

    @Test
    fun primitivesReadAndWriteUnsignedLittleEndianAtOffsets() {
        val data = ByteArray(16)
        putU32(data, 1, 0xFEDCBA98L)
        assertArrayEquals(hex("98badcfe"), data.copyOfRange(1, 5))
        assertEquals(0xFEDCBA98L, u32(data, 1))
        putU64(data, 3, 0x0123456789ABCDEFL)
        assertArrayEquals(hex("efcdab8967452301"), data.copyOfRange(3, 11))
        assertEquals(0x0123456789ABCDEFL, u64(data, 3))
        putU64(data, 0, Long.MIN_VALUE)
        assertEquals(Long.MIN_VALUE, u64(data))
        putU64(data, 0, -1)
        assertEquals(-1L, u64(data))
        assertEquals(0xFFFFFFFFL, u32(data))
        rejects { putU32(data, 0, -1) }
        rejects { putU32(data, 0, 0x100000000L) }
        for (offset in listOf(-1, data.size - 3, Int.MAX_VALUE)) {
            rejects { u32(data, offset) }
            rejects { putU32(data, offset, 0) }
        }
        for (offset in listOf(-1, data.size - 7, Int.MAX_VALUE)) {
            rejects { u64(data, offset) }
            rejects { putU64(data, offset, 0) }
        }
    }

    @Test
    fun primitivesAlignPadAndPrefixByteLengths() {
        for (size in 0..25) {
            val expectedSize = ((size + 7) / 8) * 8
            assertEquals(expectedSize, align8(size))
            val data = ByteArray(size) { (it + 1).toByte() }
            val padded = BinaryPrimitives.pad8(data)
            assertEquals(expectedSize, padded.size)
            assertArrayEquals(data, padded.copyOfRange(0, size))
            assertTrue(padded.drop(size).all { it == 0.toByte() })
            val vector = BinaryPrimitives.vectorBytes(data)
            assertEquals(size.toLong(), u64(vector))
            assertEquals(8 + expectedSize, vector.size)
            assertArrayEquals(padded, vector.copyOfRange(8, vector.size))
        }
        assertEquals(Int.MAX_VALUE - 7, align8(Int.MAX_VALUE - 7))
        rejects { align8(-1) }
        rejects { align8(Int.MAX_VALUE) }
    }

    private data class Vector(val header: Int, val start: Int, val length: Int)

    private fun vectors(data: ByteArray): List<Vector> {
        var offset = 0
        return List(4) { index ->
            val length = u64(data, offset).toInt()
            val vector = Vector(offset, offset + 8, length)
            offset += 8 + align8(length)
            if (index == 0) offset += 8
            vector
        }
    }

    private fun uints(data: ByteArray, vector: Vector): LongArray =
        LongArray(vector.length / 4) { u32(data, vector.start + it * 4) }

    private fun rejects(block: () -> Unit) {
        assertThrows(IllegalArgumentException::class.java) { block() }
    }

    private fun hex(text: String): ByteArray {
        val compact = text.filterNot { it.isWhitespace() }
        return ByteArray(compact.length / 2) { compact.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private fun referenceCrc(bytes: ByteArray): ByteArray {
        var value = 0x9F18
        for (byte in bytes) {
            value = value xor (byte.toInt() and 0xFF)
            repeat(8) {
                value = if (value and 1 == 0) value ushr 1 else (value ushr 1) xor 0x9F18
            }
        }
        return byteArrayOf(value.toByte(), (value ushr 8).toByte())
    }
}
