package org.lyaaz.fuckgboard.compiler

import java.io.File

enum class LookupInputMode { PINYIN, FLYPY }

/** Lightweight offline dictionary query helper (static dictionary cost order, not full Gboard LM). */
class OfflineLookupSession private constructor(
    private val dictionary: SystemDictionary,
    private val pinyinMapping: Map<String, Int>,
    private val flypyMapping: Map<String, Int>?,
) {
    val supportsFlypy: Boolean get() = flypyMapping != null

    fun lookup(query: String, mode: LookupInputMode, limit: Int = 20): List<StaticCandidate> {
        val trimmed = query.trim().lowercase()
        if (trimmed.isEmpty()) return emptyList()
        val key = when (mode) {
            LookupInputMode.PINYIN -> {
                val syllables = trimmed.split(Regex("[\\s']+")).filter { it.isNotEmpty() }
                if (syllables.isEmpty() || syllables.any { it !in pinyinMapping }) return emptyList()
                SyllableMapper.normalizeReading(syllables, pinyinMapping)
            }
            LookupInputMode.FLYPY -> {
                val map = flypyMapping ?: return emptyList()
                SyllableMapper.encodeFlypySequence(trimmed, map) ?: return emptyList()
            }
        }
        return dictionary.lookup(key).take(limit)
    }

    companion object {
        fun open(
            dictionaryFile: File,
            tokenFile: File,
            fuzzyFile: File,
            flypyFile: File?,
            engine: MarisaEngine,
        ): OfflineLookupSession {
            val dict = SystemDictionary.parse(dictionaryFile.readBytes(), engine)
            val fuzzyBytes = fuzzyFile.readBytes()
            val pinyinMap = SyllableMapper.load(tokenFile.readBytes(), fuzzyBytes, engine)
            val flypyMap = flypyFile?.takeIf { it.isFile }?.let { file ->
                runCatching { SyllableMapper.loadFlypy(file.readBytes(), fuzzyBytes, engine) }.getOrNull()
            }
            return OfflineLookupSession(dict, pinyinMap, flypyMap)
        }
    }
}
