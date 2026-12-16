/*
 * Plinthscapes Keyboard - Tanglish (Tamil typed in English letters) to Tamil script.
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * A phonetic, rule-based converter in the common "type as you speak" style:
 *   vanakkam -> வனக்கம், naan -> நான், romba -> ரொம்ப, irukku -> இருக்கு, veedu -> வீடு, pongal -> பொங்கல்
 * Capitals give the "other" letter: N ண, L ள, R ற, E ஏ, O ஓ, A ஆ, I ஈ, U ஊ; "zh" ழ.
 * Tamil spelling is not fully phonetic (n/N, l/L, r/R), so this is a suggestion; words the user picks
 * are remembered in [learned] so the same Tanglish spelling gives the user's own Tamil word next time.
 */
package com.plinthscapes.keyboard.tamil

object Tanglish {
    private const val PULLI = '்'

    private val vowels = linkedMapOf( // longest first matters, handled by trying lengths 2 then 1
        "aa" to ("ஆ" to "ா"), "A" to ("ஆ" to "ா"),
        "ii" to ("ஈ" to "ீ"), "ee" to ("ஈ" to "ீ"), "I" to ("ஈ" to "ீ"),
        "uu" to ("ஊ" to "ூ"), "oo" to ("ஊ" to "ூ"), "U" to ("ஊ" to "ூ"),
        "ai" to ("ஐ" to "ை"), "au" to ("ஔ" to "ௌ"),
        "E" to ("ஏ" to "ே"), "O" to ("ஓ" to "ோ"),
        "a" to ("அ" to ""), "i" to ("இ" to "ி"), "u" to ("உ" to "ு"), "e" to ("எ" to "ெ"), "o" to ("ஒ" to "ொ"),
    )

    /** Consonant clusters, longest first. Value = Tamil consonant(s) without vowel; the last one takes the vowel. */
    private val consonants = listOf(
        "ndh" to "ந்த", "nth" to "ந்த", "ngk" to "ங்க", "nch" to "ஞ்ச",
        "ksh" to "க்ஷ", "shr" to "ஶ்ர",
        "ng" to "ங்க", "nj" to "ஞ்ச", "nd" to "ண்ட", "nk" to "ங்க", "nt" to "ண்ட", "mb" to "ம்ப", "mp" to "ம்ப",
        "th" to "த", "dh" to "த", "ch" to "ச", "sh" to "ஷ", "zh" to "ழ", "tr" to "ற்ற", "rr" to "ற்ற", "RR" to "ற்ற",
        "kh" to "க", "gh" to "க", "bh" to "ப", "ph" to "ப",
        "k" to "க", "g" to "க", "c" to "ச", "s" to "ச", "S" to "ஸ", "j" to "ஜ", "t" to "ட", "T" to "ட", "d" to "ட", "D" to "ட",
        "N" to "ண", "n" to "ன", "p" to "ப", "b" to "ப", "m" to "ம", "y" to "ய", "r" to "ர", "R" to "ற", "l" to "ல", "L" to "ள",
        "v" to "வ", "w" to "வ", "h" to "ஹ", "f" to "ஃப", "z" to "ஜ", "x" to "க்ஸ", "q" to "க",
    )

    /** Tanglish spelling (lower case) -> Tamil word the user picked before. */
    val learned = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun looksLikeTanglish(word: String) = word.length >= 2 && word.all { it in 'a'..'z' || it in 'A'..'Z' }

    /** The Tamil script for a Tanglish word, or null if it has other characters. */
    fun toTamil(word: String): String? {
        if (!looksLikeTanglish(word)) return null
        learned[word.lowercase()]?.let { return it }
        val out = StringBuilder()
        var i = 0
        var atStart = true
        var pendingConsonant = false // last output was a consonant still waiting for its vowel
        while (i < word.length) {
            // vowel?
            val v = match(word, i, vowels.keys)
            if (v != null) {
                val (independent, sign) = vowels.getValue(v)
                if (pendingConsonant) { out.append(sign); pendingConsonant = false } else out.append(independent)
                i += v.length; atStart = false
                continue
            }
            // consonant cluster
            var c = consonants.firstOrNull { (k, _) -> word.startsWith(k, i) }
                ?: consonants.firstOrNull { (k, _) -> word.startsWith(k, i, ignoreCase = true) }
            if (c == null) { i++; continue }
            var tamil = c.second
            // at the start of a word "n" is ந, "nd"/"ng" are not clusters there
            if (atStart && c.first[0] == 'n' && c.first.length > 1 && c.first != "nj") { c = "n" to "ந"; tamil = "ந" }
            else if (atStart && c.first == "n") tamil = "ந"
            if (pendingConsonant) out.append(PULLI)
            // a doubled consonant: "kk", "pp", "nn", "ll", "tt" -> consonant + pulli + consonant
            out.append(tamil)
            pendingConsonant = true
            i += c.first.length
            atStart = false
        }
        if (pendingConsonant) out.append(PULLI)
        return out.toString()
    }

    private fun match(word: String, at: Int, keys: Collection<String>): String? {
        for (len in 2 downTo 1) {
            if (at + len > word.length) continue
            val part = word.substring(at, at + len)
            if (part in keys) return part
        }
        return null
    }
}
