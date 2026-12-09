package org.lyaaz.fuckgboard.compiler

object PinyinNormalizer {
    private val separators = Regex("[\\s\\p{Z}\\u0085']+")

    fun normalizeSyllable(raw: String): String {
        val syllable = raw.trim().lowercase().replace("u:", "v").trimEnd { it in '0'..'5' }
        return buildString(syllable.length) {
            for (char in syllable) {
                append(
                    when (char) {
                        'ā', 'á', 'ǎ', 'à' -> 'a'
                        'ē', 'é', 'ě', 'è' -> 'e'
                        'ī', 'í', 'ǐ', 'ì' -> 'i'
                        'ō', 'ó', 'ǒ', 'ò' -> 'o'
                        'ū', 'ú', 'ǔ', 'ù' -> 'u'
                        'ǖ', 'ǘ', 'ǚ', 'ǜ', 'ü' -> 'v'
                        'ń', 'ň', 'ǹ' -> 'n'
                        'ḿ' -> 'm'
                        else -> char
                    },
                )
            }
        }
    }

    fun splitAndNormalize(raw: String): List<String> = raw.splitToSequence(separators)
        .filter { it.isNotEmpty() }
        .map(::normalizeSyllable)
        .filter { it.isNotEmpty() }
        .toList()
}
