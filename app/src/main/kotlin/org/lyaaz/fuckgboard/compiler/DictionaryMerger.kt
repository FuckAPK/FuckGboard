package org.lyaaz.fuckgboard.compiler

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.encodePacked
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.pad8
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.putU32
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.putU64
import org.lyaaz.fuckgboard.compiler.BinaryPrimitives.vectorBytes

data class MergeStats(
    val keys: Int,
    val words: Int,
    val candidateEdges: Int,
    val newWords: Int,
    val newPairs: Int,
    val originalWordBasesAdjusted: Int,
    val originalKeyIdsChanged: Int,
    val newWordsWithExistingLmId: Int,
)

data class MergeFileResult(
    val sha256: String,
    val byteSize: Long,
    val stats: MergeStats,
)

data class VerificationStats(
    val originalKeysVerified: Int,
    val originalWordsVerified: Int,
    val originalEdgesVerified: Int,
    val additionPairsVerified: Int,
    val outputWordCrcsVerified: Int,
)

/**
 * Memory-lean Gboard system dictionary rebuilder using flat primitive arrays and streaming output.
 * Keeps peak Android JVM heap well under 100 MB even when adding all ~400k+ Rime words.
 */
object DictionaryMerger {
    fun mergeToFile(
        original: SystemDictionary,
        additions: List<AdditionEntry>,
        lmVocabulary: BigramVocabulary,
        outputFile: File,
        engine: MarisaEngine,
        checkCancelled: () -> Unit = {},
    ): MergeFileResult {
        require(original.propertyWidth == 5) { "Only 5-byte main word records are supported" }

        val origKeyCount = original.numKeys
        val origEdgeCount = original.links.size
        val addCount = additions.size
        val totalEdges = origEdgeCount + addCount

        // 1. Seed key pool with all original keys so localId == oldId for 0 until origKeyCount.
        val estNewKeys = addCount + (addCount / 2)
        val pool = CompactKeyPool(
            initialKeys = origKeyCount + estNewKeys,
            initialBytes = original.keysIndex.blob.size + estNewKeys * 12,
        )
        val origBlob = original.keysIndex.blob
        val origOffsets = original.keysIndex.offsets
        for (oldId in 0 until origKeyCount) {
            val assigned = pool.getOrAdd(origBlob, origOffsets[oldId], origOffsets[oldId + 1])
            require(assigned == oldId) { "Duplicate original key at id=$oldId" }
        }

        // 2. Collect all candidate edges (original first, additions second) into flat primitive arrays.
        val edgeReadingLocal = IntArray(totalEdges)
        val edgeWordLocal = IntArray(totalEdges)
        val edgeCost = ShortArray(totalEdges)

        var edgeCursor = 0
        val origMaxTotal = IntArray(origKeyCount)
        for (sourceId in 0 until origKeyCount) {
            val start = original.bounds[sourceId]
            val end = original.bounds[sourceId + 1]
            for (e in start until end) {
                val targetId = original.links[e]
                val rank = original.wordRank[targetId]
                val total = (original.properties5[rank * 5].toInt() and 0xFF) +
                    (original.edgeBytes[e].toInt() and 0xFF)
                edgeReadingLocal[edgeCursor] = sourceId
                edgeWordLocal[edgeCursor] = targetId
                edgeCost[edgeCursor] = total.toShort()
                edgeCursor++
                if (total > origMaxTotal[targetId]) origMaxTotal[targetId] = total
            }
        }
        require(edgeCursor == origEdgeCount) { "Original edge cursor mismatch" }

        checkCancelled()

        for (i in 0 until addCount) {
            if (i and 8191 == 0) checkCancelled()
            val row = additions[i]
            require(row.cost in 0..510) { "Cost outside byte-sum range: ${row.cost}" }
            val wordBytes = row.word.toByteArray(Charsets.UTF_8)
            val wordLocal = pool.getOrAdd(wordBytes)
            val readingLocal = pool.getOrAdd(row.key)
            if (wordLocal < origKeyCount) {
                require(original.types[wordLocal] == 1.toByte()) { "Word collides with a reading key" }
            }
            if (readingLocal < origKeyCount) {
                require(original.types[readingLocal] == 0.toByte()) { "Reading collides with a word key" }
            }
            edgeReadingLocal[edgeCursor] = readingLocal
            edgeWordLocal[edgeCursor] = wordLocal
            edgeCost[edgeCursor] = row.cost.toShort()
            edgeCursor++
        }

        val count = pool.size
        // Track word flags and base cost bounds per localId without any HashMaps.
        val isWordLocal = BooleanArray(count)
        for (oldId in 0 until origKeyCount) {
            if (original.types[oldId] == 1.toByte()) isWordLocal[oldId] = true
        }
        val hasAdded = BooleanArray(count)
        val minAdded = IntArray(count) { Int.MAX_VALUE }
        val maxAdded = IntArray(count) { 0 }
        var newWordCount = 0
        for (e in origEdgeCount until totalEdges) {
            val w = edgeWordLocal[e]
            val c = edgeCost[e].toInt()
            if (!isWordLocal[w]) {
                isWordLocal[w] = true
                newWordCount++
            }
            hasAdded[w] = true
            if (c < minAdded[w]) minAdded[w] = c
            if (c > maxAdded[w]) maxAdded[w] = c
        }

        val baseOfLocal = IntArray(count) { -1 }
        for (localId in 0 until count) {
            if (!hasAdded[localId]) continue
            val upper = if (localId < origKeyCount) {
                val oldBase = original.properties5[original.wordRank[localId] * 5].toInt() and 0xFF
                minOf(oldBase, minAdded[localId])
            } else {
                minOf(255, minAdded[localId])
            }
            val existingMax = if (localId < origKeyCount) origMaxTotal[localId] else 0
            val lower = maxOf(0, maxOf(existingMax, maxAdded[localId]) - 255)
            require(lower <= upper) {
                "Unrepresentable cost spread for ${String(pool.keyAt(localId), Charsets.UTF_8)}"
            }
            baseOfLocal[localId] = upper
        }

        checkCancelled()

        // 3. Free pool hash table before native MARISA build to minimize peak RAM.
        pool.releaseHashTable()
        val flatBlob = pool.trimmedBlob()
        val flatOffsets = pool.trimmedOffsets()
        val built = engine.buildTrieFlat(flatBlob, flatOffsets)
        checkCancelled()

        val newIdOfLocal = built.assignedIds
        require(newIdOfLocal.size == count) { "MARISA assignedIds size mismatch" }
        val localIdOfNewId = IntArray(count) { -1 }
        for (localId in 0 until count) {
            val newId = newIdOfLocal[localId]
            require(newId in 0 until count && localIdOfNewId[newId] == -1) { "Native key IDs are not unique" }
            localIdOfNewId[newId] = localId
        }

        // 4. Build type bits and 2-byte / 5-byte sparse property payloads in exact newId order.
        val totalWords = original.wordCount + newWordCount
        val types = IntArray(count)
        val props2 = ByteArray(totalWords * 2)
        val props5 = ByteArray(totalWords * 5)
        var wordCursor = 0
        var changedBases = 0
        var newWithLm = 0

        for (newId in 0 until count) {
            val localId = localIdOfNewId[newId]
            if (!isWordLocal[localId]) continue
            types[newId] = 1
            val p2Off = wordCursor * 2
            val p5Off = wordCursor * 5
            wordCursor++
            if (localId < origKeyCount) {
                val rank = original.wordRank[localId]
                props2[p2Off] = original.properties2[rank * 2]
                props2[p2Off + 1] = original.properties2[rank * 2 + 1]
                val oldOff = rank * 5
                val oldBase = original.properties5[oldOff].toInt() and 0xFF
                val base = if (baseOfLocal[localId] >= 0) baseOfLocal[localId] else oldBase
                if (base != oldBase) changedBases++
                props5[p5Off] = base.toByte()
                props5[p5Off + 1] = original.properties5[oldOff + 1]
                props5[p5Off + 2] = original.properties5[oldOff + 2]
                props5[p5Off + 3] = original.properties5[oldOff + 3]
                props5[p5Off + 4] = original.properties5[oldOff + 4]
            } else {
                val kStart = flatOffsets[localId]
                val kEnd = flatOffsets[localId + 1]
                val crc = GboardWordMetadata.crc16(flatBlob, kStart, kEnd)
                props2[p2Off] = crc[0]
                props2[p2Off + 1] = crc[1]
                val lmId = lmVocabulary.lookup(flatBlob, kStart, kEnd)
                require(lmId in 0..0xFFFF) { "LM ID does not fit existing word record" }
                if (lmId != 0) newWithLm++
                val base = baseOfLocal[localId]
                props5[p5Off] = base.toByte()
                props5[p5Off + 1] = (lmId and 0xFF).toByte()
                props5[p5Off + 2] = ((lmId ushr 8) and 0xFF).toByte()
                props5[p5Off + 3] = 0
                props5[p5Off + 4] = 0
            }
        }
        require(wordCursor == totalWords) { "Word count mismatch" }

        checkCancelled()

        // 5. Group all edges by newReadingId via counting sort (preserving original-before-added order).
        val groupCounts = IntArray(count)
        for (e in 0 until totalEdges) {
            groupCounts[newIdOfLocal[edgeReadingLocal[e]]]++
        }
        val groupStarts = IntArray(count + 1)
        for (r in 0 until count) {
            groupStarts[r + 1] = groupStarts[r] + groupCounts[r]
        }
        val writeCursor = groupStarts.copyOf(count)
        val groupedWordLocal = IntArray(totalEdges)
        val groupedCost = ShortArray(totalEdges)
        for (e in 0 until totalEdges) {
            val rNew = newIdOfLocal[edgeReadingLocal[e]]
            val pos = writeCursor[rNew]++
            groupedWordLocal[pos] = edgeWordLocal[e]
            groupedCost[pos] = edgeCost[e]
        }

        // 6. Stable-sort each reading group by cost, detect duplicates, and emit links/edgeBytes/unary.
        val links = IntArray(totalEdges)
        val edgeBytes = ByteArray(totalEdges + 1)
        val unary = ByteArray(count + 1 + totalEdges)
        unary[0] = 1
        var unaryCursor = 1
        var outEdge = 0

        for (rNew in 0 until count) {
            val s = groupStarts[rNew]
            val e = groupStarts[rNew + 1]
            val len = e - s
            if (len > 1) {
                // Verify no duplicate (reading, word) pair inside this group.
                for (i in s until e) {
                    val wi = groupedWordLocal[i]
                    for (j in (i + 1) until e) {
                        require(groupedWordLocal[j] != wi) {
                            "Addition duplicates an existing or previously added pair"
                        }
                    }
                }
                // Stable insertion sort by cost: preserves original ties and places new ties after them.
                for (i in (s + 1) until e) {
                    val keyW = groupedWordLocal[i]
                    val keyC = groupedCost[i]
                    var j = i - 1
                    while (j >= s && groupedCost[j] > keyC) {
                        groupedWordLocal[j + 1] = groupedWordLocal[j]
                        groupedCost[j + 1] = groupedCost[j]
                        j--
                    }
                    groupedWordLocal[j + 1] = keyW
                    groupedCost[j + 1] = keyC
                }
            }
            unaryCursor += len
            unary[unaryCursor++] = 1
            for (pos in s until e) {
                val wLocal = groupedWordLocal[pos]
                val total = groupedCost[pos].toInt()
                val base = if (baseOfLocal[wLocal] >= 0) {
                    baseOfLocal[wLocal]
                } else {
                    original.properties5[original.wordRank[wLocal] * 5].toInt() and 0xFF
                }
                val edge = total - base
                require(edge in 0..255) { "Edge cost cannot fit a byte: $edge" }
                links[outEdge] = newIdOfLocal[wLocal]
                edgeBytes[outEdge] = edge.toByte()
                outEdge++
            }
        }
        require(outEdge == totalEdges && unaryCursor == unary.size) { "Unary/edge cursor mismatch" }
        edgeBytes[totalEdges] = original.edgeBytes.last()

        checkCancelled()

        // 7. Stream container directly to disk with inline SHA-256 digest (no full-file ByteArray copy!).
        val maxLink = links.maxOrNull() ?: 0
        val linkWidth = if (maxLink == 0) 0 else 32 - Integer.numberOfLeadingZeros(maxLink)
        val packedLinks = encodePacked(links, linkWidth)
        val bitmap = GboardBitVector.encode(unary, original.unaryEnableSelect0, original.unaryEnableSelect1)
        val packedTypes = encodePacked(types, 1)
        val typeBytes = ByteArray(count) { types[it].toByte() }
        val sparse2 = encodeSparse(typeBytes, props2, 2)
        val sparse5 = encodeSparse(typeBytes, props5, 5)

        val digest = MessageDigest.getInstance("SHA-256")
        var bytesWritten = 0L
        outputFile.parentFile?.mkdirs()
        BufferedOutputStream(FileOutputStream(outputFile), 64 * 1024).use { rawOut ->
            val counting = object : OutputStream() {
                override fun write(b: Int) {
                    rawOut.write(b)
                    bytesWritten++
                }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    rawOut.write(b, off, len)
                    bytesWritten += len
                }
            }
            DigestOutputStream(counting, digest).use { out ->
                out.write(pad8(byteArrayOf(10, 0, 0, 0) + "MarisaTrie".toByteArray(Charsets.US_ASCII)))
                val header = ByteArray(24)
                putU64(header, 0, (links.size + 1).toLong())
                putU32(header, 8, original.headerFlagsRaw)
                putU32(header, 12, original.headerField28)
                putU64(header, 16, packedLinks.size.toLong())
                out.write(header)
                out.write(packedLinks)
                out.write(vectorBytes(edgeBytes))
                val bvLen = ByteArray(8).also { putU64(it, 0, bitmap.size.toLong()) }
                out.write(bvLen)
                out.write(bitmap)
                val trieHeader = ByteArray(16).also {
                    putU64(it, 0, built.trieBytes.size.toLong())
                    putU64(it, 8, original.trieReserved)
                }
                out.write(trieHeader)
                out.write(built.trieBytes)
                val typesLen = ByteArray(8).also { putU64(it, 0, packedTypes.size.toLong()) }
                out.write(typesLen)
                out.write(packedTypes)
                out.write(sparse2)
                out.write(sparse5)
                out.flush()
            }
        }

        val shaHex = digest.digest().joinToString("") { "%02x".format(it) }
        var keyIdsChanged = 0
        for (oldId in 0 until origKeyCount) {
            if (newIdOfLocal[oldId] != oldId) keyIdsChanged++
        }
        val stats = MergeStats(
            keys = count,
            words = totalWords,
            candidateEdges = links.size,
            newWords = newWordCount,
            newPairs = addCount,
            originalWordBasesAdjusted = changedBases,
            originalKeyIdsChanged = keyIdsChanged,
            newWordsWithExistingLmId = newWithLm,
        )
        return MergeFileResult(shaHex, bytesWritten, stats)
    }

    /** Zero-HashMap preservation verifier operating directly on CompactKeyIndex slices. */
    fun verifyPreserved(
        original: SystemDictionary,
        merged: SystemDictionary,
        additions: List<AdditionEntry>,
        checkCancelled: () -> Unit = {},
    ): VerificationStats {
        val origBlob = original.keysIndex.blob
        val origOffsets = original.keysIndex.offsets
        val origCount = original.numKeys

        // Map oldId -> newId once in a primitive IntArray (~2 MB) instead of repeated hashing.
        val newIdOfOld = IntArray(origCount)
        val oldIdOfNew = IntArray(merged.numKeys) { -1 }
        for (oldId in 0 until origCount) {
            if (oldId and 16383 == 0) checkCancelled()
            val newId = merged.indexOf(origBlob, origOffsets[oldId], origOffsets[oldId + 1])
            require(newId >= 0) { "Original key missing in merged dictionary" }
            newIdOfOld[oldId] = newId
            oldIdOfNew[newId] = oldId
            require(original.types[oldId] == merged.types[newId]) { "Existing key changed type" }
            if (original.types[oldId] == 1.toByte()) {
                val oldRank = original.wordRank[oldId]
                val newRank = merged.wordRank[newId]
                require(
                    original.properties2[oldRank * 2] == merged.properties2[newRank * 2] &&
                        original.properties2[oldRank * 2 + 1] == merged.properties2[newRank * 2 + 1],
                ) { "Existing CRC changed" }
                for (b in 1 until 5) {
                    require(original.properties5[oldRank * 5 + b] == merged.properties5[newRank * 5 + b]) {
                        "Existing LM ID/flags changed"
                    }
                }
            }
        }

        // Verify every original candidate edge retains its exact total cost and relative tie order.
        for (oldId in 0 until origCount) {
            if (oldId and 16383 == 0) checkCancelled()
            val oStart = original.bounds[oldId]
            val oEnd = original.bounds[oldId + 1]
            if (oStart == oEnd) continue
            val newId = newIdOfOld[oldId]
            val mStart = merged.bounds[newId]
            val mEnd = merged.bounds[newId + 1]
            var oCursor = oStart
            for (mEdge in mStart until mEnd) {
                val mWordId = merged.links[mEdge]
                val mOldWordId = oldIdOfNew[mWordId]
                if (mOldWordId < 0) continue
                // Skip if this old word was newly added to this reading (not originally in [oStart, oEnd)).
                var inOriginal = false
                for (k in oStart until oEnd) {
                    if (original.links[k] == mOldWordId) {
                        inOriginal = true
                        break
                    }
                }
                if (!inOriginal) continue
                require(oCursor < oEnd && original.links[oCursor] == mOldWordId) {
                    "Original candidate relative order changed"
                }
                val oldRank = original.wordRank[mOldWordId]
                val oldTotal = (original.properties5[oldRank * 5].toInt() and 0xFF) +
                    (original.edgeBytes[oCursor].toInt() and 0xFF)
                val newRank = merged.wordRank[mWordId]
                val newTotal = (merged.properties5[newRank * 5].toInt() and 0xFF) +
                    (merged.edgeBytes[mEdge].toInt() and 0xFF)
                require(oldTotal == newTotal) { "Original candidate total cost changed" }
                oCursor++
            }
            require(oCursor == oEnd) { "Original candidate missing in merged reading group" }
        }

        // Verify every added (word, reading, cost) exists in merged dictionary.
        for (i in additions.indices) {
            if (i and 8191 == 0) checkCancelled()
            val row = additions[i]
            val rNew = merged.indexOf(row.key)
            val wNew = merged.indexOf(row.word.toByteArray(Charsets.UTF_8))
            require(rNew >= 0 && wNew >= 0) { "Added key missing in merged dictionary" }
            val mStart = merged.bounds[rNew]
            val mEnd = merged.bounds[rNew + 1]
            var found = false
            for (mEdge in mStart until mEnd) {
                if (merged.links[mEdge] == wNew) {
                    val rank = merged.wordRank[wNew]
                    val total = (merged.properties5[rank * 5].toInt() and 0xFF) +
                        (merged.edgeBytes[mEdge].toInt() and 0xFF)
                    if (total == row.cost) {
                        found = true
                        break
                    }
                }
            }
            require(found) { "Added pair not present at desired cost" }
        }

        merged.verifyAllWordCrcs()

        return VerificationStats(
            originalKeysVerified = origCount,
            originalWordsVerified = original.wordCount,
            originalEdgesVerified = original.links.size,
            additionPairsVerified = additions.size,
            outputWordCrcsVerified = merged.wordCount,
        )
    }

    private fun encodeSparse(types: ByteArray, values: ByteArray, width: Int): ByteArray {
        val last = types.indexOfLast { it == 1.toByte() }
        val trimmed = if (last >= 0) types.copyOf(last + 1) else ByteArray(0)
        val bitmap = GboardBitVector.encode(trimmed, select0 = false, select1 = false)
        val wordCount = types.count { it == 1.toByte() }
        require(values.size == wordCount * width) { "Sparse property count mismatch" }
        val valueBlock = vectorBytes(values)
        val bodySize = 8 + bitmap.size + valueBlock.size
        val result = ByteArray(8 + bodySize + 8)
        putU32(result, 0, (4 + bodySize).toLong())
        putU32(result, 4, 0L)
        putU64(result, 8, bitmap.size.toLong())
        bitmap.copyInto(result, 16)
        valueBlock.copyInto(result, 16 + bitmap.size)
        putU64(result, 8 + bodySize, width.toLong())
        return result
    }
}
