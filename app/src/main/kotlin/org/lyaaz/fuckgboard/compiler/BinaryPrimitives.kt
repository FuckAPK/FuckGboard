package org.lyaaz.fuckgboard.compiler

/** Little-endian MARISA primitives. Unsigned 32-bit values use Long. */
object BinaryPrimitives {
    data class PackedArray(val values: LongArray, val width: Int, val endOffset: Int)

    data class PackedIntArray(val values: IntArray, val width: Int, val endOffset: Int)

    fun align8(value: Int): Int {
        require(value >= 0 && value <= Int.MAX_VALUE - 7) { "Aligned size exceeds JVM array limit" }
        return (value + 7) and -8
    }

    fun u32(data: ByteArray, offset: Int = 0): Long {
        requireRange(data, offset, 4)
        var value = 0L
        for (i in 0 until 4) {
            value = value or ((data[offset + i].toLong() and 0xFF) shl (8 * i))
        }
        return value
    }

    /** The full unsigned 64-bit bit pattern, represented by a signed Long. */
    fun u64(data: ByteArray, offset: Int = 0): Long {
        requireRange(data, offset, 8)
        var value = 0L
        for (i in 0 until 8) {
            value = value or ((data[offset + i].toLong() and 0xFF) shl (8 * i))
        }
        return value
    }

    fun putU32(data: ByteArray, offset: Int, value: Long) {
        require(value in 0..0xFFFFFFFFL) { "Value exceeds UInt32" }
        requireRange(data, offset, 4)
        for (i in 0 until 4) data[offset + i] = (value ushr (8 * i)).toByte()
    }

    fun putU64(data: ByteArray, offset: Int, value: Long) {
        requireRange(data, offset, 8)
        for (i in 0 until 8) data[offset + i] = (value ushr (8 * i)).toByte()
    }

    fun pad8(data: ByteArray): ByteArray {
        val size = align8(data.size)
        return if (size == data.size) data else data.copyOf(size)
    }

    /** UInt64 byte length, payload, then zero padding to an eight-byte boundary. */
    fun vectorBytes(values: ByteArray): ByteArray {
        val payloadSize = align8(values.size)
        require(payloadSize <= Int.MAX_VALUE - 8) { "Vector exceeds JVM array limit" }
        val data = ByteArray(8 + payloadSize)
        putU64(data, 0, values.size.toLong())
        values.copyInto(data, 8)
        return data
    }

    fun encodePacked(values: LongArray, width: Int): ByteArray =
        encodePacked(values.size, width) { values[it] }

    /** At width 32, negative Ints represent unsigned values with the same bits. */
    fun encodePacked(values: IntArray, width: Int): ByteArray =
        encodePacked(values.size, width) { values[it].toLong() and 0xFFFFFFFFL }

    fun readPacked(data: ByteArray, offset: Int = 0): PackedArray {
        val layout = packedLayout(data, offset)
        val values = LongArray(layout.count)
        unpack(data, offset + 8, layout) { index, value -> values[index] = value }
        return PackedArray(values, layout.width, layout.endOffset)
    }

    /** Width-32 results retain their unsigned bit patterns in signed Ints. */
    fun readPackedInts(data: ByteArray, offset: Int = 0): PackedIntArray {
        val layout = packedLayout(data, offset)
        val values = IntArray(layout.count)
        unpack(data, offset + 8, layout) { index, value -> values[index] = value.toInt() }
        return PackedIntArray(values, layout.width, layout.endOffset)
    }

    private data class PackedLayout(val count: Int, val width: Int, val endOffset: Int)

    private fun packedLayout(data: ByteArray, offset: Int): PackedLayout {
        requireRange(data, offset, 8)
        val count = u32(data, offset)
        val width = u32(data, offset + 4)
        require(count <= Int.MAX_VALUE && width <= 32) { "Invalid packed count or width" }
        val size = packedSize(count.toInt(), width.toInt())
        require(size <= data.size - offset) { "Truncated packed array" }
        return PackedLayout(count.toInt(), width.toInt(), offset + size)
    }

    private fun packedSize(count: Int, width: Int): Int {
        require(width in 0..32) { "Packed width must be in 0..32" }
        val bytes = (count.toLong() * width + 7) / 8
        require(bytes <= Int.MAX_VALUE - 15) { "Packed array exceeds JVM array limit" }
        return 8 + align8(bytes.toInt())
    }

    private inline fun encodePacked(count: Int, width: Int, valueAt: (Int) -> Long): ByteArray {
        val data = ByteArray(packedSize(count, width))
        putU32(data, 0, count.toLong())
        putU32(data, 4, width.toLong())
        val mask = (1L shl width) - 1
        for (i in 0 until count) {
            val value = valueAt(i)
            require(value in 0..mask) { "Value does not fit packed width" }
            val bit = i.toLong() * width
            val shift = (bit and 7).toInt()
            val start = 8 + (bit / 8).toInt()
            val shifted = value shl shift
            for (byte in 0 until (shift + width + 7) / 8) {
                data[start + byte] = (data[start + byte].toInt() or (shifted ushr (byte * 8)).toInt()).toByte()
            }
        }
        return data
    }

    private inline fun unpack(
        data: ByteArray,
        offset: Int,
        layout: PackedLayout,
        store: (Int, Long) -> Unit,
    ) {
        val mask = (1L shl layout.width) - 1
        for (i in 0 until layout.count) {
            val bit = i.toLong() * layout.width
            val shift = (bit and 7).toInt()
            val start = offset + (bit / 8).toInt()
            var value = 0L
            for (byte in 0 until (shift + layout.width + 7) / 8) {
                value = value or ((data[start + byte].toLong() and 0xFF) shl (byte * 8))
            }
            store(i, (value ushr shift) and mask)
        }
    }

    private fun requireRange(data: ByteArray, offset: Int, length: Int) {
        require(offset >= 0 && length <= data.size && offset <= data.size - length) {
            "Truncated binary value at offset $offset"
        }
    }
}
