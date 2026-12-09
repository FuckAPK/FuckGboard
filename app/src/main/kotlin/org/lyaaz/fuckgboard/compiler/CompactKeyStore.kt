package org.lyaaz.fuckgboard.compiler

/**
 * Memory-compact flat byte-slice table with primitive open-addressing lookup.
 * Avoids millions of boxed ByteArray / ByteKey / HashMap.Node allocations on Android ART.
 */
class CompactKeyIndex(
    val blob: ByteArray,
    val offsets: IntArray, // length = numKeys + 1
) {
    val size: Int get() = offsets.size - 1
    private val mask: Int
    private val slots: IntArray // 0 = empty, otherwise keyId + 1

    init {
        val count = size
        var cap = 16
        while (cap < count * 2) cap = cap shl 1
        mask = cap - 1
        slots = IntArray(cap)
        for (id in 0 until count) {
            val start = offsets[id]
            val end = offsets[id + 1]
            var pos = hashSlice(blob, start, end) and mask
            while (slots[pos] != 0) {
                pos = (pos + 1) and mask
            }
            slots[pos] = id + 1
        }
    }

    fun keyStart(id: Int): Int = offsets[id]
    fun keyEnd(id: Int): Int = offsets[id + 1]
    fun keyLength(id: Int): Int = offsets[id + 1] - offsets[id]

    fun keyAt(id: Int): ByteArray = blob.copyOfRange(offsets[id], offsets[id + 1])

    fun indexOf(key: ByteArray, start: Int = 0, end: Int = key.size): Int {
        var pos = hashSlice(key, start, end) and mask
        while (true) {
            val entry = slots[pos]
            if (entry == 0) return -1
            val id = entry - 1
            if (sliceEquals(blob, offsets[id], offsets[id + 1], key, start, end)) {
                return id
            }
            pos = (pos + 1) and mask
        }
    }

    fun compareKeys(idA: Int, idB: Int): Int =
        compareSlices(blob, offsets[idA], offsets[idA + 1], blob, offsets[idB], offsets[idB + 1])

    companion object {
        fun hashSlice(data: ByteArray, start: Int, end: Int): Int {
            var h = -2128831035 // FNV-1a 32-bit offset basis
            for (i in start until end) {
                h = (h xor (data[i].toInt() and 0xFF)) * 16777619
            }
            h = h xor (h ushr 16)
            return h
        }

        fun sliceEquals(a: ByteArray, aStart: Int, aEnd: Int, b: ByteArray, bStart: Int, bEnd: Int): Boolean {
            val len = aEnd - aStart
            if (len != bEnd - bStart) return false
            for (i in 0 until len) {
                if (a[aStart + i] != b[bStart + i]) return false
            }
            return true
        }

        fun compareSlices(a: ByteArray, aStart: Int, aEnd: Int, b: ByteArray, bStart: Int, bEnd: Int): Int {
            val lenA = aEnd - aStart
            val lenB = bEnd - bStart
            val minLen = minOf(lenA, lenB)
            for (i in 0 until minLen) {
                val va = a[aStart + i].toInt() and 0xFF
                val vb = b[bStart + i].toInt() and 0xFF
                if (va != vb) return va - vb
            }
            return lenA - lenB
        }
    }
}

/**
 * Append-only deduplicating key pool backed by flat primitive arrays.
 * Produces the exact (blob, offsets) layout expected by MarisaNative.buildTrieFlat with zero object churn.
 */
class CompactKeyPool(initialKeys: Int = 65536, initialBytes: Int = 1024 * 1024) {
    private var blob = ByteArray(maxOf(initialBytes, 64))
    private var blobSize = 0
    private var offsets = IntArray(maxOf(initialKeys, 16) + 1)
    private var count = 0
    private var slots: IntArray
    private var mask: Int

    init {
        var cap = 32
        while (cap < initialKeys * 2) cap = cap shl 1
        slots = IntArray(cap)
        mask = cap - 1
    }

    val size: Int get() = count

    fun getOrAdd(data: ByteArray, start: Int = 0, end: Int = data.size): Int {
        val hash = CompactKeyIndex.hashSlice(data, start, end)
        var pos = hash and mask
        while (true) {
            val entry = slots[pos]
            if (entry == 0) break
            val id = entry - 1
            if (CompactKeyIndex.sliceEquals(blob, offsets[id], offsets[id + 1], data, start, end)) {
                return id
            }
            pos = (pos + 1) and mask
        }

        if ((count + 1) * 10 >= slots.size * 6) {
            rehash(slots.size shl 1)
            pos = hash and mask
            while (slots[pos] != 0) pos = (pos + 1) and mask
        }

        val len = end - start
        ensureBlobCapacity(blobSize + len)
        if (len > 0) data.copyInto(blob, blobSize, start, end)
        blobSize += len

        val id = count++
        if (count >= offsets.size) {
            offsets = offsets.copyOf(offsets.size + (offsets.size ushr 1) + 16)
        }
        offsets[count] = blobSize
        slots[pos] = id + 1
        return id
    }

    fun indexOf(data: ByteArray, start: Int = 0, end: Int = data.size): Int {
        var pos = CompactKeyIndex.hashSlice(data, start, end) and mask
        while (true) {
            val entry = slots[pos]
            if (entry == 0) return -1
            val id = entry - 1
            if (CompactKeyIndex.sliceEquals(blob, offsets[id], offsets[id + 1], data, start, end)) {
                return id
            }
            pos = (pos + 1) and mask
        }
    }

    fun keyStart(id: Int): Int = offsets[id]
    fun keyEnd(id: Int): Int = offsets[id + 1]
    fun rawBlob(): ByteArray = blob
    fun keyAt(id: Int): ByteArray = blob.copyOfRange(offsets[id], offsets[id + 1])

    fun crc16At(id: Int): ByteArray = GboardWordMetadata.crc16(blob, offsets[id], offsets[id + 1])

    /** Returns trimmed (blob, offsets) ready for native MARISA build and releases the hash table if desired. */
    fun trimmedBlob(): ByteArray = if (blobSize == blob.size) blob else blob.copyOf(blobSize)
    fun trimmedOffsets(): IntArray = if (count + 1 == offsets.size) offsets else offsets.copyOf(count + 1)

    fun releaseHashTable() {
        slots = IntArray(0)
        mask = 0
    }

    private fun ensureBlobCapacity(needed: Int) {
        if (needed <= blob.size) return
        var next = blob.size
        while (next < needed) {
            next = next + (next ushr 1) + 4096
        }
        blob = blob.copyOf(next)
    }

    private fun rehash(newCap: Int) {
        val newSlots = IntArray(newCap)
        val newMask = newCap - 1
        for (id in 0 until count) {
            var pos = CompactKeyIndex.hashSlice(blob, offsets[id], offsets[id + 1]) and newMask
            while (newSlots[pos] != 0) pos = (pos + 1) and newMask
            newSlots[pos] = id + 1
        }
        slots = newSlots
        mask = newMask
    }
}
