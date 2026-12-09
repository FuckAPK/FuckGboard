package org.lyaaz.fuckgboard.compiler

import androidx.annotation.Keep

/** Flat packed representation of all keys read from a MARISA trie. */
@Keep
class MarisaReadResult(
    val keysBlob: ByteArray,
    val keyOffsets: IntArray,
    val ioSize: Int,
    val numNodes: Int,
) {
    val numKeys: Int get() = keyOffsets.size - 1

    fun keyAt(index: Int): ByteArray =
        keysBlob.copyOfRange(keyOffsets[index], keyOffsets[index + 1])

    fun allKeys(): List<ByteArray> = List(numKeys) { keyAt(it) }
}

/** Result of building a new MARISA trie: serialized blob and exact assigned IDs per input key. */
@Keep
class MarisaBuildResult(
    val trieBytes: ByteArray,
    val assignedIds: IntArray,
)

/** Abstraction over native MARISA operations so JVM tests can supply a test engine. */
interface MarisaEngine {
    fun readTrie(data: ByteArray, offset: Int, length: Int = data.size - offset): MarisaReadResult
    fun buildTrie(keys: List<ByteArray>): MarisaBuildResult
    fun buildTrieFlat(keysBlob: ByteArray, keyOffsets: IntArray): MarisaBuildResult {
        val count = keyOffsets.size - 1
        val list = List(count) { i -> keysBlob.copyOfRange(keyOffsets[i], keyOffsets[i + 1]) }
        return buildTrie(list)
    }
    fun lookupKey(data: ByteArray, offset: Int, length: Int, query: ByteArray): Int
}

@Keep
object MarisaNative : MarisaEngine {
    init {
        System.loadLibrary("fuckgboard_marisa")
    }

    @JvmStatic
    private external fun nativeReadTrie(data: ByteArray, offset: Int, length: Int): MarisaReadResult

    @JvmStatic
    private external fun nativeBuildTrie(keysBlob: ByteArray, keyOffsets: IntArray): MarisaBuildResult

    @JvmStatic
    private external fun nativeLookupKey(data: ByteArray, offset: Int, length: Int, query: ByteArray): Int

    override fun readTrie(data: ByteArray, offset: Int, length: Int): MarisaReadResult =
        nativeReadTrie(data, offset, length)

    override fun buildTrieFlat(keysBlob: ByteArray, keyOffsets: IntArray): MarisaBuildResult =
        nativeBuildTrie(keysBlob, keyOffsets)

    override fun buildTrie(keys: List<ByteArray>): MarisaBuildResult {
        var total = 0L
        for (key in keys) {
            total += key.size
            require(total <= Int.MAX_VALUE) { "Total MARISA key length exceeds JVM array limit" }
        }
        val blob = ByteArray(total.toInt())
        val offsets = IntArray(keys.size + 1)
        var cursor = 0
        for (i in keys.indices) {
            val key = keys[i]
            key.copyInto(blob, cursor)
            cursor += key.size
            offsets[i + 1] = cursor
        }
        return nativeBuildTrie(blob, offsets)
    }

    override fun lookupKey(data: ByteArray, offset: Int, length: Int, query: ByteArray): Int =
        nativeLookupKey(data, offset, length, query)
}
