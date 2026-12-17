/*
 * Plinthscapes Keyboard - Tanglish (Tamil written in Latin letters) word list. No Tamil script (owner's choice).
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * resources/com/plinthscapes/keyboard/words/tanglish.txt: everyday chat words written for this keyboard, then
 * romanized spellings from the Dakshina dataset (Google Research, CC BY-SA 4.0).
 */
package com.plinthscapes.keyboard.words

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

object TanglishPack {
    private class Entry(val word: String, val rank: Int, val chat: Boolean, val variant: String)

    private val entries: List<Entry> by lazy {
        val out = ArrayList<Entry>()
        try {
            TanglishPack::class.java.getResourceAsStream("/com/plinthscapes/keyboard/words/tanglish.txt")?.bufferedReader()?.useLines { lines ->
                lines.filter { it.isNotBlank() && !it.startsWith("#") }.forEachIndexed { i, line ->
                    val parts = line.split('\t')
                    val w = parts[0].trim().lowercase(Locale.ROOT)
                    if (w.isNotEmpty()) out += Entry(w, i, parts.getOrNull(1) == "c", variantKey(w))
                }
            }
        } catch (e: Exception) { }
        out
    }
    private val sorted: List<Entry> by lazy { entries.sortedBy { it.word } }
    private val sortedKeys: List<String> by lazy { sorted.map { it.word } }
    private val byVariant: Map<String, List<Entry>> by lazy { entries.groupBy { it.variant } }

    /** The user's own spelling for a variant group, learned from what they type (their spelling wins). */
    private val preferred = ConcurrentHashMap<String, String>()

    val size: Int get() = entries.size

    /** After "Forget everything" or a restore: the learned spellings start again. */
    fun forgetPreferences() = preferred.clear()

    fun contains(word: String): Boolean = sortedKeys.binarySearch(word.lowercase(Locale.ROOT)) >= 0

    /** Everyday chat words, for swipe typing (the long Dakshina list would make swiping less accurate). */
    fun chatWords(): List<String> = entries.filter { it.chat }.map { it.word }

    /** Called for each word the user commits: if it spells a Tanglish word differently, prefer their spelling. */
    fun noteUserWord(word: String) {
        val w = word.lowercase(Locale.ROOT)
        if (w.length < 2 || w.any { !it.isLetter() }) return
        val v = variantKey(w)
        if (byVariant.containsKey(v)) preferred[v] = w
    }

    /**
     * Up to [limit] Tanglish words starting with [prefix] (3+ letters), most common first,
     * with each spelling group shown once, in the user's own spelling when known.
     */
    fun completions(prefix: String, limit: Int): List<String> {
        if (prefix.length < 3) return emptyList()
        val p = prefix.lowercase(Locale.ROOT)
        var i = sortedKeys.binarySearch(p).let { if (it < 0) -it - 1 else it }
        val found = ArrayList<Entry>()
        while (i < sorted.size && sortedKeys[i].startsWith(p)) { found += sorted[i]; i++ }
        val seen = HashSet<String>()
        return found.sortedBy { it.rank }.mapNotNull { e ->
            if (!seen.add(e.variant)) null else preferred[e.variant]?.takeIf { it.startsWith(p) } ?: e.word
        }.take(limit)
    }

    /**
     * Spelling-variant key: seri/sari are not merged (different vowels), but romba/rombaa, vandhu/vanthu,
     * irukku/iruku, saapadu/sapadu are.
     */
    fun variantKey(word: String): String {
        var w = word.lowercase(Locale.ROOT)
        w = w.replace("zh", "l").replace("dh", "t").replace("th", "t").replace("sh", "s").replace("ph", "f").replace('w', 'v')
        val sb = StringBuilder()
        for (c in w) if (sb.isEmpty() || sb.last() != c) sb.append(c) // aa->a, kk->k, ee->e
        return sb.toString()
    }
}
