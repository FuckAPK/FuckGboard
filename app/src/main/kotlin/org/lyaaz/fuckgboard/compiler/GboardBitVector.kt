package org.lyaaz.fuckgboard.compiler

import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.align8
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.putU32
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.putU64
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.u32
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.u64

data class DecodedBitVector(
    val bits: ByteArray,
    val enableSelect0: Boolean,
    val enableSelect1: Boolean,
)

/** Canonical external MARISA BitVectors, including regenerated rank/select indexes. */
object GboardBitVector {
    fun encode(bits: ByteArray, select0: Boolean = false, select1: Boolean = false): ByteArray {
        var numOnes = 0
        for (bit in bits) {
            require(bit == 0.toByte() || bit == 1.toByte()) { "Bits must contain only 0 and 1" }
            numOnes += bit.toInt()
        }
        val unitsSize = ((bits.size.toLong() + 63) / 64 * 8).toInt()
        val ranksSize = rankSize(unitsSize)
        val zerosSize = selectSize(bits.size - numOnes, select0)
        val onesSize = selectSize(numOnes, select1)
        val size = 40L + unitsSize + align8(ranksSize) + align8(zerosSize) + align8(onesSize)
        require(size <= Int.MAX_VALUE) { "BitVector exceeds JVM array limit" }
        val data = ByteArray(size.toInt())
        putU64(data, 0, unitsSize.toLong())
        val metadata = 8 + unitsSize
        putU32(data, metadata, bits.size.toLong())
        putU32(data, metadata + 4, numOnes.toLong())
        val ranks = metadata + 16
        putU64(data, ranks - 8, ranksSize.toLong())
        val zeros = ranks + align8(ranksSize) + 8
        putU64(data, zeros - 8, zerosSize.toLong())
        val ones = zeros + align8(zerosSize) + 8
        putU64(data, ones - 8, onesSize.toLong())

        var seenOnes = 0
        var zeroCursor = zeros
        var oneCursor = ones
        for (position in bits.indices) {
            if (bits[position] == 1.toByte()) {
                val byte = 8 + position / 8
                data[byte] = (data[byte].toInt() or (1 shl (position % 8))).toByte()
                if (select1 && seenOnes % 512 == 0) {
                    putU32(data, oneCursor, position.toLong())
                    oneCursor += 4
                }
                seenOnes++
            } else if (select0 && (position - seenOnes) % 512 == 0) {
                putU32(data, zeroCursor, position.toLong())
                zeroCursor += 4
            }
        }
        if (select0) putU32(data, zeroCursor, bits.size.toLong())
        if (select1) putU32(data, oneCursor, bits.size.toLong())
        var rankCursor = ranks
        forEachRank(data, 8, unitsSize, numOnes) { absolute, low, high ->
            putU32(data, rankCursor, absolute.toLong())
            putU32(data, rankCursor + 4, low.toLong() and 0xFFFFFFFFL)
            putU32(data, rankCursor + 8, high.toLong() and 0xFFFFFFFFL)
            rankCursor += 12
        }
        return data
    }

    fun decode(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): DecodedBitVector {
        require(offset >= 0 && length >= 0 && offset <= data.size && length <= data.size - offset) {
            "Invalid BitVector slice"
        }
        val reader = Reader(data, offset, offset + length)
        val units = reader.vector(8, "units")
        require(reader.end - reader.position >= 8) { "Truncated bit_size/num_ones" }
        val bitSize = u32(data, reader.position)
        val numOnes = u32(data, reader.position + 4)
        reader.position += 8
        require(bitSize <= Int.MAX_VALUE) { "Bit size exceeds JVM array limit" }
        require(units.length.toLong() == (bitSize + 63) / 64 * 8) { "Units length does not match bit_size" }
        require(numOnes <= bitSize) { "num_ones exceeds bit_size" }
        val usedBytes = ((bitSize + 7) / 8).toInt()
        for (i in usedBytes until units.length) {
            require(data[units.start + i] == 0.toByte()) { "Nonzero unused unit bytes" }
        }
        if (bitSize % 8 != 0L) {
            val last = data[units.start + usedBytes - 1].toInt() and 0xFF
            require(last ushr (bitSize % 8).toInt() == 0) { "Nonzero unused bits in final byte" }
        }
        val ranks = reader.vector(12, "ranks")
        val zeros = reader.vector(4, "select0")
        val ones = reader.vector(4, "select1")
        require(reader.position == reader.end) { "Unexpected trailing bytes" }
        val select0 = zeros.length != 0
        val select1 = ones.length != 0
        require(ranks.length == rankSize(units.length)) { "Incorrect rank index length" }
        require(zeros.length == selectSize((bitSize - numOnes).toInt(), select0)) { "Incorrect select0 length" }
        require(ones.length == selectSize(numOnes.toInt(), select1)) { "Incorrect select1 length" }

        val bits = ByteArray(bitSize.toInt())
        var actualOnes = 0
        var zeroCursor = zeros.start
        var oneCursor = ones.start
        for (position in bits.indices) {
            val bit = (data[units.start + position / 8].toInt() ushr (position % 8)) and 1
            bits[position] = bit.toByte()
            if (bit != 0) {
                if (select1 && actualOnes % 512 == 0) {
                    require(oneCursor < ones.start + ones.length - 4) { "Missing select1 sample" }
                    require(u32(data, oneCursor) == position.toLong()) { "Incorrect select1 sample" }
                    oneCursor += 4
                }
                actualOnes++
            } else if (select0 && (position - actualOnes) % 512 == 0) {
                require(zeroCursor < zeros.start + zeros.length - 4) { "Missing select0 sample" }
                require(u32(data, zeroCursor) == position.toLong()) { "Incorrect select0 sample" }
                zeroCursor += 4
            }
        }
        require(actualOnes.toLong() == numOnes) { "num_ones does not match logical bits" }
        if (select0) {
            require(zeroCursor == zeros.start + zeros.length - 4 && u32(data, zeroCursor) == bitSize) {
                "Incorrect select0 terminal index"
            }
        }
        if (select1) {
            require(oneCursor == ones.start + ones.length - 4 && u32(data, oneCursor) == bitSize) {
                "Incorrect select1 terminal index"
            }
        }
        var rankCursor = ranks.start
        forEachRank(data, units.start, units.length, actualOnes) { absolute, low, high ->
            require(
                u32(data, rankCursor) == absolute.toLong() &&
                    u32(data, rankCursor + 4) == (low.toLong() and 0xFFFFFFFFL) &&
                    u32(data, rankCursor + 8) == (high.toLong() and 0xFFFFFFFFL),
            ) { "Rank indexes do not match MARISA build_index" }
            rankCursor += 12
        }
        return DecodedBitVector(bits, select0, select1)
    }

    private fun rankSize(unitsSize: Int): Int = ((unitsSize.toLong() + 63) / 64 * 12 + 12).toInt()

    private fun selectSize(occurrences: Int, enabled: Boolean): Int =
        if (enabled) (((occurrences.toLong() + 511) / 512 + 1) * 4).toInt() else 0

    private inline fun forEachRank(
        data: ByteArray,
        offset: Int,
        length: Int,
        numOnes: Int,
        emit: (Int, Int, Int) -> Unit,
    ) {
        var absolute = 0
        for (block in 0 until length step 64) {
            val blockAbsolute = absolute
            var low = 0
            var high = 0
            for (word in 0 until 8) {
                val position = block + word * 8
                if (position < length) absolute += java.lang.Long.bitCount(u64(data, offset + position))
                val relative = absolute - blockAbsolute
                when (word) {
                    0 -> low = relative
                    1 -> low = low or (relative shl 7)
                    2 -> low = low or (relative shl 15)
                    3 -> low = low or (relative shl 23)
                    4 -> high = relative
                    5 -> high = high or (relative shl 9)
                    6 -> high = high or (relative shl 18)
                }
            }
            emit(blockAbsolute, low, high)
        }
        emit(numOnes, 0, 0)
    }

    private data class VectorSlice(val start: Int, val length: Int)

    private class Reader(val data: ByteArray, var position: Int, val end: Int) {
        fun vector(itemSize: Int, name: String): VectorSlice {
            require(end - position >= 8) { "Truncated $name length" }
            val length = u64(data, position)
            require(length >= 0 && length % itemSize == 0L) { "Invalid $name byte length" }
            val start = position + 8
            val next = start.toLong() + length + ((-length) and 7)
            require(length <= end - start && next <= end) { "Truncated $name payload" }
            val payloadEnd = start + length.toInt()
            for (i in payloadEnd until next.toInt()) {
                require(data[i] == 0.toByte()) { "Nonzero $name alignment bytes" }
            }
            position = next.toInt()
            return VectorSlice(start, length.toInt())
        }
    }
}
