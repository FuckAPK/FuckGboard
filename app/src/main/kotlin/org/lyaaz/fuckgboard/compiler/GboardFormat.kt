package org.lyaaz.fuckgboard.compiler

import java.nio.charset.StandardCharsets
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.align8
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.readPackedInts
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.u32
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.u64

/** Immutable byte-array key with content equality for arbitrary binary MARISA keys (including non-UTF8). */
class ByteKey(val bytes: ByteArray) : Comparable<ByteKey> {
    private val cachedHash: Int = bytes.contentHashCode()

    override fun equals(other: Any?): Boolean =
        this === other || (other is ByteKey && bytes.contentEquals(other.bytes))

    override fun hashCode(): Int = cachedHash

    override fun compareTo(other: ByteKey): Int {
        val min = minOf(bytes.size, other.bytes.size)
        for (i in 0 until min) {
            val a = bytes[i].toInt() and 0xFF
            val b = other.bytes[i].toInt() and 0xFF
            if (a != b) return a - b
        }
        return bytes.size - other.bytes.size
    }

    fun utf8(): String = String(bytes, StandardCharsets.UTF_8)
}

data class StaticCandidate(
    val word: String,
    val marisaId: Int,
    val baseCost: Int,
    val edgeByte: Int,
    val totalCost: Int,
    val lmId: Int,
    val flags: Int,
)

data class SparsePropertyLayout(
    val offset: Int,
    val frame: Long,
    val bitmapSize: Long,
    val valueOffset: Int,
    val byteCount: Int,
    val elementBytes: Int,
    val end: Int,
)

/** Parsed Gboard MarisaTrie system dictionary container backed by flat primitive arrays for low Android heap usage. */
class SystemDictionary private constructor(
    val keysIndex: CompactKeyIndex,
    val links: IntArray,
    val linkWidth: Int,
    val edgeBytes: ByteArray,
    val bounds: IntArray,
    val types: ByteArray,
    val properties2: ByteArray,
    val properties5: ByteArray,
    val propertyWidth: Int,
    val wordRank: IntArray, // -1 if not a word key, otherwise 0..wordCount-1
    val wordCount: Int,
    val trieOffset: Int,
    val trieSize: Int,
    val trieNodes: Int,
    val trieReserved: Long,
    val unaryEnableSelect0: Boolean,
    val unaryEnableSelect1: Boolean,
    val headerFlagsRaw: Long,
    val headerField28: Long,
) {
    val numKeys: Int get() = keysIndex.size

    fun indexOf(key: ByteArray, start: Int = 0, end: Int = key.size): Int =
        keysIndex.indexOf(key, start, end)

    fun lookup(readingKey: ByteArray): List<StaticCandidate> {
        val index = keysIndex.indexOf(readingKey)
        if (index < 0) return emptyList()
        val start = bounds[index]
        val end = bounds[index + 1]
        if (start == end) return emptyList()
        val results = ArrayList<StaticCandidate>(end - start)
        for (edge in start until end) {
            val wordId = links[edge]
            val rank = wordRank[wordId]
            val baseOff = rank * propertyWidth
            val baseCost = properties5[baseOff].toInt() and 0xFF
            val edgeByte = edgeBytes[edge].toInt() and 0xFF
            val lmId = if (propertyWidth >= 3) {
                (properties5[baseOff + 1].toInt() and 0xFF) or
                    ((properties5[baseOff + 2].toInt() and 0xFF) shl 8)
            } else 0
            val flags = if (propertyWidth >= 5) properties5[baseOff + 4].toInt() and 0xFF else 0
            val ks = keysIndex.keyStart(wordId)
            val ke = keysIndex.keyEnd(wordId)
            results.add(
                StaticCandidate(
                    word = String(keysIndex.blob, ks, ke - ks, StandardCharsets.UTF_8),
                    marisaId = wordId,
                    baseCost = baseCost,
                    edgeByte = edgeByte,
                    totalCost = baseCost + edgeByte,
                    lmId = lmId,
                    flags = flags,
                )
            )
        }
        return results
    }

    fun verifyAllWordCrcs() {
        val blob = keysIndex.blob
        val offsets = keysIndex.offsets
        for (id in 0 until numKeys) {
            val rank = wordRank[id]
            if (rank < 0) continue
            val expected = GboardWordMetadata.crc16(blob, offsets[id], offsets[id + 1])
            val off = rank * 2
            require(
                properties2[off] == expected[0] && properties2[off + 1] == expected[1],
            ) { "Original CRC16 mismatch for word key id=$id" }
        }
    }

    companion object {
        val MAGIC = "We love Marisa.\u0000".toByteArray(StandardCharsets.US_ASCII)
        private val CONTAINER_HEADER = byteArrayOf(10, 0, 0, 0) + "MarisaTrie".toByteArray(StandardCharsets.US_ASCII)

        fun findMagic(data: ByteArray, startOffset: Int = 0): Int {
            outer@ for (i in startOffset..(data.size - MAGIC.size)) {
                for (j in MAGIC.indices) {
                    if (data[i + j] != MAGIC[j]) continue@outer
                }
                return i
            }
            return -1
        }

        fun parse(data: ByteArray, engine: MarisaEngine): SystemDictionary {
            require(data.size >= 48) { "System dictionary file is truncated" }
            for (i in CONTAINER_HEADER.indices) {
                require(data[i] == CONTAINER_HEADER[i]) { "Unsupported system dictionary container header" }
            }
            val trieOffset = findMagic(data)
            require(trieOffset >= 48) { "No embedded MARISA trie found in system dictionary" }

            val read = engine.readTrie(data, trieOffset, data.size - trieOffset)
            val keyCount = read.numKeys
            val keysIndex = CompactKeyIndex(read.keysBlob, read.keyOffsets)

            val packedLinks = readPackedInts(data, 40)
            require(u64(data, 32) == (packedLinks.endOffset - 40).toLong()) { "Packed links block length mismatch" }
            val links = packedLinks.values
            val edgeCountLong = u64(data, packedLinks.endOffset)
            require(edgeCountLong == (links.size + 1).toLong() && edgeCountLong == u64(data, 16)) {
                "Candidate edge count mismatch"
            }
            val edgeCount = edgeCountLong.toInt()
            val edgeStart = packedLinks.endOffset + 8
            require(edgeStart + edgeCount <= data.size) { "Truncated edge bytes" }
            val edgeBytes = data.copyOfRange(edgeStart, edgeStart + edgeCount)

            val bitmapOffset = align8(edgeStart + edgeCount)
            val bitmapSizeLong = u64(data, bitmapOffset)
            require(bitmapSizeLong in 0..Int.MAX_VALUE) { "Invalid unary bitmap size" }
            val bitmapSize = bitmapSizeLong.toInt()
            require(bitmapOffset + 8 + bitmapSize + 16 == trieOffset) { "Unary bitmap does not align with trie offset" }
            require(u64(data, trieOffset - 16) == read.ioSize.toLong()) { "Trie io_size header mismatch" }

            val decodedUnary = GboardBitVector.decode(data, bitmapOffset + 8, bitmapSize)
            val logicalBits = keyCount + 1 + links.size
            require(decodedUnary.bits.size == logicalBits) { "Unary bitvector length mismatch" }

            val bounds = IntArray(keyCount + 1)
            var groupIndex = -1
            var run = 0
            var totalEdges = 0
            for (bit in 0 until logicalBits) {
                if (decodedUnary.bits[bit] != 0.toByte()) {
                    if (groupIndex == -1) {
                        require(run == 0) { "Missing sentinel 1 at start of unary bitmap" }
                        groupIndex = 0
                    } else {
                        require(groupIndex < keyCount) { "Unary bitmap has more groups than keys" }
                        totalEdges += run
                        bounds[groupIndex + 1] = totalEdges
                        groupIndex++
                        run = 0
                    }
                } else {
                    run++
                }
            }
            require(run == 0 && groupIndex == keyCount && totalEdges == links.size) {
                "Unary bitmap group boundaries do not match links"
            }

            val endTrie = trieOffset + read.ioSize
            val typeBlockSize = u64(data, endTrie)
            val packedTypes = readPackedInts(data, endTrie + 8)
            require(packedTypes.width == 1 && packedTypes.values.size == keyCount) {
                "Invalid type bit array"
            }
            require((packedTypes.endOffset - endTrie - 8).toLong() == typeBlockSize) {
                "Type bit array block size mismatch"
            }
            val types = ByteArray(keyCount) { packedTypes.values[it].toByte() }
            for (targetId in links) {
                require(targetId in 0 until keyCount && types[targetId] == 1.toByte()) {
                    "Candidate link targets non-word key id=$targetId"
                }
            }

            val wordRank = IntArray(keyCount) { -1 }
            var wordCount = 0
            for (i in types.indices) {
                if (types[i] == 1.toByte()) {
                    wordRank[i] = wordCount++
                }
            }

            val (sparse1, props2) = readSparse(data, packedTypes.endOffset, types, wordCount)
            val (sparse2, props5) = readSparse(data, sparse1.end, types, wordCount)
            require(sparse2.end == data.size) { "Trailing bytes after second sparse property table" }
            require(sparse1.elementBytes == 2) { "Expected 2-byte CRC property table" }

            return SystemDictionary(
                keysIndex = keysIndex,
                links = links,
                linkWidth = packedLinks.width,
                edgeBytes = edgeBytes,
                bounds = bounds,
                types = types,
                properties2 = props2,
                properties5 = props5,
                propertyWidth = sparse2.elementBytes,
                wordRank = wordRank,
                wordCount = wordCount,
                trieOffset = trieOffset,
                trieSize = read.ioSize,
                trieNodes = read.numNodes,
                trieReserved = u64(data, trieOffset - 8),
                unaryEnableSelect0 = decodedUnary.enableSelect0,
                unaryEnableSelect1 = decodedUnary.enableSelect1,
                headerFlagsRaw = u32(data, 24),
                headerField28 = u32(data, 28),
            )
        }

        private fun readSparse(
            data: ByteArray,
            offset: Int,
            types: ByteArray,
            wordCount: Int,
        ): Pair<SparsePropertyLayout, ByteArray> {
            val frame = u32(data, offset)
            val bitmapSize = u64(data, offset + 8)
            val bitmapBytes = u64(data, offset + 16)
            require(bitmapSize in 0..Int.MAX_VALUE && bitmapBytes in 0..Int.MAX_VALUE) {
                "Invalid sparse bitmap sizes"
            }
            val bitmapStart = offset + 24
            val bitmapLen = bitmapBytes.toInt()
            for (i in types.indices) {
                val byteIdx = i ushr 3
                val bit = if (byteIdx < bitmapLen) {
                    (data[bitmapStart + byteIdx].toInt() ushr (i and 7)) and 1
                } else 0
                require(bit == types[i].toInt()) { "Sparse property bitmap does not match type bits at $i" }
            }
            val valuePos = offset + 16 + bitmapSize.toInt()
            val countLong = u64(data, valuePos)
            require(countLong in 0..Int.MAX_VALUE) { "Invalid sparse value byte count" }
            val count = countLong.toInt()
            val values = data.copyOfRange(valuePos + 8, valuePos + 8 + count)
            val end = align8(valuePos + 8 + count)
            val widthLong = u64(data, end)
            require(widthLong in 1..64) { "Invalid sparse element width" }
            val width = widthLong.toInt()
            require(end.toLong() == offset.toLong() + 4L + frame) { "Sparse property frame length mismatch" }
            require(count.toLong() == wordCount.toLong() * width) { "Sparse property byte count mismatch" }
            return SparsePropertyLayout(
                offset = offset,
                frame = frame,
                bitmapSize = bitmapSize,
                valueOffset = valuePos + 8,
                byteCount = count,
                elementBytes = width,
                end = end + 8,
            ) to values
        }
    }
}

/** Parsed ForwardTokenDictionary (pinyin_token_v_3 / tokens_shuangpin_flypy). */
data class TokenDictionary(
    val keys: List<String>,
    val metadata: IntArray,
) {
    companion object {
        private val HEADER = byteArrayOf(22, 0, 0, 0) +
            "ForwardTokenDictionary".toByteArray(StandardCharsets.US_ASCII)

        fun parse(data: ByteArray, engine: MarisaEngine): TokenDictionary {
            require(data.size >= 64) { "Token dictionary is truncated" }
            for (i in HEADER.indices) {
                require(data[i] == HEADER[i]) { "Unsupported ForwardTokenDictionary header" }
            }
            val expectedTrieSize = u64(data, 32)
            val read = engine.readTrie(data, 48, data.size - 48)
            require(read.ioSize.toLong() == expectedTrieSize) { "Token dictionary trie size mismatch" }
            var offset = 48 + read.ioSize
            val protoSize = u32(data, offset).toInt()
            offset = align8(offset + 4 + protoSize)
            val metaArray = readPackedInts(data, offset)
            require(metaArray.values.size == read.numKeys) { "Token metadata count mismatch" }
            val keys = read.allKeys().map { String(it, StandardCharsets.UTF_8) }
            return TokenDictionary(keys, metaArray.values)
        }
    }
}

/** Reads pinyin_token_v_3 + pinyin_fuzzy_expansion_default to map syllables to canonical PUA UTF-8 keys. */
object SyllableMapper {
    fun load(
        pinyinTokenBytes: ByteArray,
        fuzzyExpansionBytes: ByteArray,
        engine: MarisaEngine,
    ): Map<String, Int> {
        val tokens = TokenDictionary.parse(pinyinTokenBytes, engine)
        val singleExpansion = parseSingleTargetExpansions(fuzzyExpansionBytes)
        val result = LinkedHashMap<String, Int>(tokens.keys.size)
        for (i in tokens.keys.indices) {
            val key = tokens.keys[i]
            val meta = tokens.metadata[i]
            if ((meta ushr 16) == 0x20 || key == "<unused_token>") continue
            val canonical = singleExpansion[meta] ?: meta
            result[key] = canonical and 0xFFFF
        }
        return result
    }

    fun loadFlypy(
        flypyTokenBytes: ByteArray,
        fuzzyExpansionBytes: ByteArray,
        engine: MarisaEngine,
    ): Map<String, Int> {
        val tokens = TokenDictionary.parse(flypyTokenBytes, engine)
        val singleExpansion = parseSingleTargetExpansions(fuzzyExpansionBytes)
        val result = LinkedHashMap<String, Int>(tokens.keys.size)
        for (i in tokens.keys.indices) {
            val key = tokens.keys[i]
            val meta = tokens.metadata[i]
            if ((meta ushr 16) == 0x20 || key == "<unused_token>") continue
            val canonical = singleExpansion[meta] ?: meta
            result[key] = canonical and 0xFFFF
        }
        return result
    }

    fun normalizeReading(reading: List<String>, mapping: Map<String, Int>): ByteArray {
        val sb = StringBuilder(reading.size)
        for (syllable in reading) {
            val code = mapping[syllable]
                ?: throw IllegalArgumentException("Unsupported syllable: $syllable")
            sb.append(code.toChar())
        }
        return sb.toString().toByteArray(StandardCharsets.UTF_8)
    }

    /** Encodes a flypy keystroke sequence (pairs of lowercase ASCII letters) into PUA UTF-8 bytes. */
    fun encodeFlypySequence(input: String, flypyMapping: Map<String, Int>): ByteArray? {
        val clean = input.trim().lowercase().replace(" ", "")
        if (clean.isEmpty() || clean.length % 2 != 0) return null
        val sb = StringBuilder(clean.length / 2)
        var i = 0
        while (i < clean.length) {
            val pair = clean.substring(i, i + 2)
            val code = flypyMapping[pair] ?: return null
            sb.append(code.toChar())
            i += 2
        }
        return sb.toString().toByteArray(StandardCharsets.UTF_8)
    }

    private fun parseSingleTargetExpansions(expander: ByteArray): Map<Int, Int> {
        var offset = align8(4 + u32(expander, 0).toInt())
        offset = align8(offset + 4 + u32(expander, offset).toInt())
        val sourceCount = u64(expander, offset).toInt()
        val sources = readPackedInts(expander, offset + 8)
        val counts = readPackedInts(expander, sources.endOffset)
        val targets = readPackedInts(expander, counts.endOffset)
        require(
            sources.values.size == sourceCount &&
                counts.values.size == sourceCount &&
                counts.values.sum() == targets.values.size,
        ) { "Unsupported default expansion shape" }
        val single = HashMap<Int, Int>()
        var cursor = 0
        for (i in 0 until sourceCount) {
            val count = counts.values[i]
            if (count == 1) {
                single[sources.values[i]] = targets.values[cursor]
            }
            cursor += count
        }
        return single
    }
}

/** Compact LM vocabulary lookup backed by flat primitive arrays (~2 MB vs ~15 MB HashMap). */
class BigramVocabulary(
    private val segments: List<Pair<CompactKeyIndex, Int>>,
) {
    fun lookup(data: ByteArray, start: Int = 0, end: Int = data.size): Int {
        for ((index, base) in segments) {
            val id = index.indexOf(data, start, end)
            if (id >= 0) return base + id
        }
        return 0
    }

    companion object {
        fun load(bigramBytes: ByteArray, engine: MarisaEngine): BigramVocabulary {
            require(bigramBytes.size >= 64) { "pinyin_bigram is truncated" }
            val secondStart = u32(bigramBytes, 12).toInt()
            val segments = ArrayList<Pair<CompactKeyIndex, Int>>(2)
            for (start in intArrayOf(32, secondStart)) {
                val magicOffset = SystemDictionary.findMagic(bigramBytes, start)
                require(magicOffset >= start) { "Missing MARISA trie in pinyin_bigram segment at $start" }
                val read = engine.readTrie(bigramBytes, magicOffset, bigramBytes.size - magicOffset)
                val base = u64(bigramBytes, start + 48).toInt()
                segments.add(CompactKeyIndex(read.keysBlob, read.keyOffsets) to base)
            }
            return BigramVocabulary(segments)
        }
    }
}
