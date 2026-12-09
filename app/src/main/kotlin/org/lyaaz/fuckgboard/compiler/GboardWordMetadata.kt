package org.lyaaz.fuckgboard.compiler

/** Reflected CRC-16/0x9F18, initialized to 0x9F18, without a final XOR. */
object GboardWordMetadata {
    private val table = IntArray(256) { byte ->
        var value = byte
        repeat(8) {
            value = (value ushr 1) xor if (value and 1 != 0) 0x9F18 else 0
        }
        value
    }

    fun crc16(bytes: ByteArray): ByteArray = crc16(bytes, 0, bytes.size)

    fun crc16(bytes: ByteArray, start: Int, end: Int): ByteArray {
        var value = 0x9F18
        for (i in start until end) {
            value = (value ushr 8) xor table[(value xor bytes[i].toInt()) and 0xFF]
        }
        return byteArrayOf(value.toByte(), (value ushr 8).toByte())
    }

    /** Exact UTF-8 bytes: no normalization or terminating NUL. */
    fun crc16(text: String): ByteArray = crc16(text.toByteArray(Charsets.UTF_8))
}
