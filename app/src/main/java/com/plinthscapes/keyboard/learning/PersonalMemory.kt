/*
 * Plinthscapes Keyboard - personal learning memory.
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * Pure Kotlin (no Android classes), so it can be unit tested on the laptop.
 * Keeps statistics only: words, 2-word and 3-word sequences, picks, rejections and
 * "typed X but kept Y" corrections, each with a strength that fades over time.
 * Whole sentences or messages are never stored.
 */
package com.plinthscapes.keyboard.learning

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.Locale
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** Which kind of app the text is typed in. Words are ranked a little higher in the kind of app they are used in. */
enum class AppGroup {
    CHAT, EMAIL, WORK, OTHER;

    companion object {
        private val chat = setOf(
            "com.whatsapp", "com.whatsapp.w4b", "org.telegram.messenger", "org.thoughtcrime.securesms",
            "com.google.android.apps.messaging", "com.samsung.android.messaging", "com.instagram.android",
            "com.facebook.orca", "com.google.android.apps.dynamite", "com.discord",
        )
        private val email = setOf(
            "com.google.android.gm", "com.microsoft.office.outlook", "com.samsung.android.email.provider",
            "com.zoho.mail", "ch.protonmail.android",
        )

        fun forPackage(packageName: String?): AppGroup = when {
            packageName == null -> OTHER
            packageName in chat -> CHAT
            packageName in email -> EMAIL
            packageName.startsWith("com.plinthscapes") -> WORK
            else -> OTHER
        }
    }
}

/** A strength that halves every [halfLifeSeconds] unless it is used again. */
class Strength(var value: Double = 0.0, var lastSeconds: Long = 0) {
    fun at(nowSeconds: Long, halfLifeSeconds: Double): Double {
        if (value <= 0.0) return 0.0
        val age = max(0L, nowSeconds - lastSeconds).toDouble()
        return value * 0.5.pow(age / halfLifeSeconds)
    }

    fun add(amount: Double, nowSeconds: Long, halfLifeSeconds: Double) {
        value = max(0.0, at(nowSeconds, halfLifeSeconds) + amount)
        lastSeconds = nowSeconds
    }
}

class WordEntry(var display: String) {
    val uses = Strength()
    val picks = Strength()
    val rejects = Strength()
    /** Not faded: how many times in total, used to decide if a word is "known" and for the My typing screen later. */
    var total = 0
    val perGroup = IntArray(AppGroup.entries.size)
    var blocked = false
    /** Times seen capitalised in the middle of a sentence vs in lower case, to learn names like "Plinthscapes". */
    var capitalisedMidSentence = 0
    var lowerMidSentence = 0
}

data class Ranked(val word: String, val strength: Double)

class PersonalMemory(
    /** How fast unused words fade. 60 days by default. */
    val halfLifeSeconds: Double = 60.0 * 24 * 3600,
    val rejectHalfLifeSeconds: Double = 30.0 * 24 * 3600,
    /** A word must be used this many times before it is suggested on its own (so one-off typos are not learned). */
    val minUsesToSuggest: Int = 2,
    val maxWords: Int = 30_000,
    val maxSequences: Int = 120_000,
) {
    private val words = HashMap<String, WordEntry>()
    /** key "a\u0001b" (b follows a) or "a\u0001b\u0001c" (c follows a b) */
    private val sequences = HashMap<String, Strength>()
    /** key "a" or "a\u0001b": total strength of everything that followed this context */
    private val followTotals = HashMap<String, Strength>()
    /** key "typed\u0001rejected": the user undid an autocorrection from typed to rejected */
    private val corrections = HashMap<String, Strength>()

    private class Recent(val key: String, val seqKeys: List<String>, val ctxKeys: List<String>, val seconds: Long)
    private val recent = ArrayDeque<Recent>()

    @Volatile var changeCount = 0L
        private set

    val wordCount: Int @Synchronized get() = words.size
    val sequenceCount: Int @Synchronized get() = sequences.size

    // ------------------------------------------------------------------ learning

    /**
     * Learn one committed word.
     * @param prev1 the word just before it (null at the start of a sentence or field)
     * @param prev2 the word before prev1
     * @param startOfSentence true if the word starts a sentence (its capital letter then tells us nothing)
     */
    @Synchronized
    fun learnWord(word: String, prev1: String?, prev2: String?, group: AppGroup, startOfSentence: Boolean, nowSeconds: Long) {
        val clean = cleanWord(word) ?: return
        val key = keyOf(clean)
        val entry = words.getOrPut(key) { WordEntry(clean) }
        entry.uses.add(1.0, nowSeconds, halfLifeSeconds)
        entry.total++
        entry.perGroup[group.ordinal]++
        if (!startOfSentence) {
            if (clean[0].isUpperCase() && clean.drop(1).any { it.isLowerCase() }) entry.capitalisedMidSentence++
            else if (clean == clean.lowercase(Locale.ROOT)) entry.lowerMidSentence++
        }
        entry.display = when {
            entry.capitalisedMidSentence > entry.lowerMidSentence -> clean.replaceFirstChar { it.uppercaseChar() }
            entry.lowerMidSentence > 0 -> clean.lowercase(Locale.ROOT)
            else -> entry.display
        }
        if (clean.any { it.isUpperCase() } && clean.drop(1).any { it.isUpperCase() } && !startOfSentence) entry.display = clean // e.g. "GST", "ShreeRam"

        val seqKeys = ArrayList<String>(2)
        val ctxKeys = ArrayList<String>(2)
        val p1 = prev1?.let { cleanWord(it) }?.let { keyOf(it) }
        val p2 = prev2?.let { cleanWord(it) }?.let { keyOf(it) }
        if (p1 != null) {
            seqKeys += p1 + SEP + key; ctxKeys += p1
            if (p2 != null) { seqKeys += p2 + SEP + p1 + SEP + key; ctxKeys += p2 + SEP + p1 }
        }
        seqKeys.forEach { sequences.getOrPut(it) { Strength() }.add(1.0, nowSeconds, halfLifeSeconds) }
        ctxKeys.forEach { followTotals.getOrPut(it) { Strength() }.add(1.0, nowSeconds, halfLifeSeconds) }

        recent.addLast(Recent(key, seqKeys, ctxKeys, nowSeconds))
        while (recent.size > 30) recent.removeFirst()
        changeCount++
        if (words.size > maxWords || sequences.size > maxSequences) prune(nowSeconds)
    }

    /** The user tapped this suggestion. */
    @Synchronized
    fun onPicked(word: String, nowSeconds: Long) {
        val clean = cleanWord(word) ?: return
        val entry = words.getOrPut(keyOf(clean)) { WordEntry(clean) }
        entry.picks.add(1.0, nowSeconds, halfLifeSeconds)
        entry.rejects.add(-0.5, nowSeconds, rejectHalfLifeSeconds) // picking a word forgives an old rejection a little
        changeCount++
    }

    /**
     * The keyboard changed [typed] into [corrected] and the user undid it.
     * [corrected] is penalised (more strongly when the same word is typed again) and [typed] becomes a known word.
     */
    @Synchronized
    fun onCorrectionUndone(typed: String, corrected: String, nowSeconds: Long) {
        val t = cleanWord(typed) ?: return
        val c = cleanWord(corrected) ?: return
        if (keyOf(t) == keyOf(c)) return
        // remove what was just learned for the wrong word
        forgetRecent(c, nowSeconds, withinSeconds = 120)
        words[keyOf(c)]?.rejects?.add(1.0, nowSeconds, rejectHalfLifeSeconds)
        corrections.getOrPut(keyOf(t) + SEP + keyOf(c)) { Strength() }.add(1.0, nowSeconds, rejectHalfLifeSeconds)
        val entry = words.getOrPut(keyOf(t)) { WordEntry(t) }
        // the user insisted on this spelling: treat it as known straight away
        entry.uses.add(1.0, nowSeconds, halfLifeSeconds)
        entry.total = max(entry.total + 1, minUsesToSuggest)
        changeCount++
    }

    /** A word was deleted with backspace right after it was typed: undo what was learned from it. */
    @Synchronized
    fun onWordDeleted(word: String, nowSeconds: Long) {
        val clean = cleanWord(word) ?: return
        if (forgetRecent(clean, nowSeconds, withinSeconds = 120)) changeCount++
    }

    private fun forgetRecent(word: String, nowSeconds: Long, withinSeconds: Long): Boolean {
        val key = keyOf(word)
        val it = recent.indexOfLast { it.key == key && nowSeconds - it.seconds <= withinSeconds }
        if (it < 0) return false
        val r = recent.removeAt(it)
        words[key]?.let { e ->
            e.uses.add(-1.0, nowSeconds, halfLifeSeconds)
            e.total = max(0, e.total - 1)
            if (e.total == 0 && e.picks.value <= 0.0) words.remove(key)
        }
        r.seqKeys.forEach { k -> sequences[k]?.let { s -> s.add(-1.0, nowSeconds, halfLifeSeconds); if (s.value <= 0.01) sequences.remove(k) } }
        r.ctxKeys.forEach { k -> followTotals[k]?.let { s -> s.add(-1.0, nowSeconds, halfLifeSeconds); if (s.value <= 0.01) followTotals.remove(k) } }
        return true
    }

    @Synchronized
    fun setBlocked(word: String, blocked: Boolean) {
        val clean = cleanWord(word) ?: return
        words.getOrPut(keyOf(clean)) { WordEntry(clean) }.blocked = blocked
        changeCount++
    }

    /** Marks the memory as changed so it is saved (e.g. after a restore). */
    @Synchronized
    fun markChanged() { changeCount++ }

    @Synchronized
    fun clear() {
        words.clear(); sequences.clear(); followTotals.clear(); corrections.clear(); recent.clear()
        changeCount++
    }

    // ------------------------------------------------------------------ using what was learned

    /** True if the user has used this word enough that it should never be "corrected" away. */
    @Synchronized
    fun isKnown(word: String): Boolean {
        val e = words[keyOf(word)] ?: return false
        return !e.blocked && e.total >= minUsesToSuggest
    }

    @Synchronized
    fun isBlocked(word: String): Boolean = words[keyOf(word)]?.blocked == true

    /** Display form of a learned word, e.g. "plinthscapes" -> "Plinthscapes". */
    @Synchronized
    fun displayOf(word: String): String? = words[keyOf(word)]?.display

    /**
     * How much to multiply a dictionary suggestion's score by, from what the user has done before.
     * 1.0 = no change; above 1 = rank higher; below 1 = rank lower.
     */
    @Synchronized
    fun multiplier(word: String, typed: String, prev1: String?, prev2: String?, group: AppGroup, nowSeconds: Long): Double {
        val key = keyOf(word)
        var m = 1.0
        val e = words[key]
        if (e != null) {
            if (e.blocked) return 0.0
            val uses = e.uses.at(nowSeconds, halfLifeSeconds)
            val context = contextProbability(key, prev1, prev2, nowSeconds)
            val groupShare = if (e.total > 0) e.perGroup[group.ordinal].toDouble() / e.total else 0.0
            m += 0.25 * log2(1 + uses)
            m += 1.5 * context
            m += 0.3 * groupShare * min(1.0, uses / 5.0)
            m += 0.15 * log2(1 + e.picks.at(nowSeconds, halfLifeSeconds))
            m *= 0.5.pow(e.rejects.at(nowSeconds, rejectHalfLifeSeconds))
        }
        if (typed.isNotEmpty()) {
            val undone = corrections[keyOf(typed) + SEP + key]?.at(nowSeconds, rejectHalfLifeSeconds) ?: 0.0
            if (undone > 0) m *= 0.15.pow(undone)
        }
        return m.coerceIn(0.0, 4.0)
    }

    /**
     * Learned words that start with [prefix] (case is ignored), best first.
     * The strength mixes how often and how recently the word was used and how well it fits after prev1/prev2.
     */
    @Synchronized
    fun completions(prefix: String, prev1: String?, prev2: String?, group: AppGroup, nowSeconds: Long, limit: Int): List<Ranked> {
        if (prefix.isEmpty()) return emptyList()
        val p = keyOf(prefix)
        val out = ArrayList<Ranked>()
        for ((key, e) in words) {
            if (e.blocked || e.total < minUsesToSuggest || !key.startsWith(p)) continue
            out += Ranked(e.display, score(key, e, prev1, prev2, group, nowSeconds))
        }
        return out.sortedByDescending { it.strength }.take(limit)
    }

    /** What the user usually types next after prev1 (and prev2), best first. */
    @Synchronized
    fun nextWords(prev1: String?, prev2: String?, group: AppGroup, nowSeconds: Long, limit: Int): List<Ranked> {
        val p1 = prev1?.let { cleanWord(it) }?.let { keyOf(it) } ?: return emptyList()
        val prefix = p1 + SEP
        val out = HashMap<String, Double>()
        for ((k, s) in sequences) {
            if (!k.startsWith(prefix)) continue
            val rest = k.substring(prefix.length)
            if (rest.contains(SEP)) continue
            val e = words[rest] ?: continue
            if (e.blocked || s.at(nowSeconds, halfLifeSeconds) < 0.9) continue // seen at least about once recently
            out[rest] = score(rest, e, prev1, prev2, group, nowSeconds)
        }
        return out.entries.sortedByDescending { it.value }.take(limit).map { Ranked(words[it.key]!!.display, it.value) }
    }

    private fun score(key: String, e: WordEntry, prev1: String?, prev2: String?, group: AppGroup, nowSeconds: Long): Double {
        val uses = e.uses.at(nowSeconds, halfLifeSeconds)
        val ctx = contextProbability(key, prev1, prev2, nowSeconds)
        val groupShare = if (e.total > 0) e.perGroup[group.ordinal].toDouble() / e.total else 0.0
        val s = (0.25 * log2(1 + uses) + 1.5 * ctx + 0.2 * groupShare + 0.1 * log2(1 + e.picks.at(nowSeconds, halfLifeSeconds)))
        return s * 0.5.pow(e.rejects.at(nowSeconds, rejectHalfLifeSeconds))
    }

    /** Probability that [key] follows prev2 prev1, mixing the 3-word and 2-word memories. 0..1 */
    private fun contextProbability(key: String, prev1: String?, prev2: String?, nowSeconds: Long): Double {
        val p1 = prev1?.let { cleanWord(it) }?.let { keyOf(it) } ?: return 0.0
        val bi = ratio(p1 + SEP + key, p1, nowSeconds)
        val p2 = prev2?.let { cleanWord(it) }?.let { keyOf(it) } ?: return bi
        val triCtx = followTotals[p2 + SEP + p1]?.at(nowSeconds, halfLifeSeconds) ?: 0.0
        if (triCtx <= 0.0) return bi
        val tri = ratio(p2 + SEP + p1 + SEP + key, p2 + SEP + p1, nowSeconds)
        // trust the 3-word memory more as it grows
        val w = triCtx / (triCtx + 2.0)
        return w * tri + (1 - w) * bi
    }

    private fun ratio(seqKey: String, ctxKey: String, nowSeconds: Long): Double {
        val total = followTotals[ctxKey]?.at(nowSeconds, halfLifeSeconds) ?: return 0.0
        if (total <= 0.0) return 0.0
        val s = sequences[seqKey]?.at(nowSeconds, halfLifeSeconds) ?: return 0.0
        return (s / total).coerceIn(0.0, 1.0)
    }

    // ------------------------------------------------------------------ housekeeping

    /** Drop the faintest memories when the store gets big. Blocked words are kept. */
    @Synchronized
    fun prune(nowSeconds: Long) {
        if (words.size > maxWords) {
            val drop = words.entries.filter { !it.value.blocked }
                .sortedBy { it.value.uses.at(nowSeconds, halfLifeSeconds) + it.value.picks.at(nowSeconds, halfLifeSeconds) }
                .take(words.size - (maxWords * 9 / 10)).map { it.key }
            drop.forEach { words.remove(it) }
        }
        if (sequences.size > maxSequences) {
            val drop = sequences.entries.sortedBy { it.value.at(nowSeconds, halfLifeSeconds) }
                .take(sequences.size - (maxSequences * 9 / 10)).map { it.key }
            drop.forEach { sequences.remove(it) }
        }
        corrections.entries.removeAll { it.value.at(nowSeconds, rejectHalfLifeSeconds) < 0.05 }
        changeCount++
    }

    /** Words the user uses (known, not blocked), with a 0-255 frequency like the dictionaries, for swipe typing. */
    @Synchronized
    fun knownWords(nowSeconds: Long): List<Pair<String, Int>> =
        words.values.filter { !it.blocked && it.total >= minUsesToSuggest }
            .map { it.display to (120 + 30 * log2(1 + it.uses.at(nowSeconds, halfLifeSeconds))).toInt().coerceIn(0, 255) }

    /** Learned words for a review screen, most used first. */
    @Synchronized
    fun topWords(nowSeconds: Long, limit: Int): List<Pair<String, Int>> =
        words.values.filter { !it.blocked && it.total > 0 }
            .sortedByDescending { it.uses.at(nowSeconds, halfLifeSeconds) }
            .take(limit).map { it.display to it.total }

    // ------------------------------------------------------------------ saving

    @Synchronized
    fun writeTo(out: DataOutputStream) {
        out.writeInt(MAGIC)
        out.writeInt(VERSION)
        out.writeInt(words.size)
        for ((k, e) in words) {
            out.writeUTF(k); out.writeUTF(e.display)
            writeStrength(out, e.uses); writeStrength(out, e.picks); writeStrength(out, e.rejects)
            out.writeInt(e.total); out.writeBoolean(e.blocked)
            out.writeInt(e.capitalisedMidSentence); out.writeInt(e.lowerMidSentence)
            out.writeInt(e.perGroup.size); e.perGroup.forEach { out.writeInt(it) }
        }
        writeMap(out, sequences); writeMap(out, followTotals); writeMap(out, corrections)
    }

    @Synchronized
    fun readFrom(input: DataInputStream) {
        if (input.readInt() != MAGIC) throw IOException("not a Plinthscapes memory file")
        val version = input.readInt()
        if (version > VERSION) throw IOException("memory file is from a newer version ($version)")
        clear()
        repeat(input.readInt()) {
            val k = input.readUTF()
            val e = WordEntry(input.readUTF())
            readStrength(input, e.uses); readStrength(input, e.picks); readStrength(input, e.rejects)
            e.total = input.readInt(); e.blocked = input.readBoolean()
            e.capitalisedMidSentence = input.readInt(); e.lowerMidSentence = input.readInt()
            val n = input.readInt()
            repeat(n) { i -> val v = input.readInt(); if (i < e.perGroup.size) e.perGroup[i] = v }
            words[k] = e
        }
        readMap(input, sequences); readMap(input, followTotals); readMap(input, corrections)
        changeCount = 0
    }

    private fun writeStrength(out: DataOutputStream, s: Strength) { out.writeDouble(s.value); out.writeLong(s.lastSeconds) }
    private fun readStrength(input: DataInputStream, s: Strength) { s.value = input.readDouble(); s.lastSeconds = input.readLong() }
    private fun writeMap(out: DataOutputStream, map: Map<String, Strength>) {
        out.writeInt(map.size)
        for ((k, s) in map) { out.writeUTF(k); writeStrength(out, s) }
    }
    private fun readMap(input: DataInputStream, map: HashMap<String, Strength>) {
        repeat(input.readInt()) { val k = input.readUTF(); val s = Strength(); readStrength(input, s); map[k] = s }
    }

    companion object {
        private const val SEP = "\u0001"
        private const val MAGIC = 0x50534B4D // "PSKM"
        private const val VERSION = 1

        fun keyOf(word: String): String = word.lowercase(Locale.ROOT)

        /**
         * Only real words are learned: letters (any script, so Tamil works too), with inner ' - or digits.
         * Single letters, numbers, links, emails and very long strings are ignored.
         */
        fun cleanWord(raw: String): String? {
            val w = raw.trim().trim('\'', '"', '(', ')', '[', ']', ',', '.', '!', '?', ';', ':')
            if (w.length < 2 || w.length > 40) return null
            if (w.contains(SEP) || w.any { it.isWhitespace() }) return null
            if (w.contains('@') || w.contains("://") || w.contains('/')) return null
            if (w.none { it.isLetter() }) return null
            if (w.count { it.isDigit() } * 2 > w.length) return null // mostly numbers: phone numbers, amounts, codes
            if (!w.all { it.isLetterOrDigit() || it == '\'' || it == '-' || Character.getType(it) == Character.NON_SPACING_MARK.toInt() || Character.getType(it) == Character.COMBINING_SPACING_MARK.toInt() }) return null
            return w
        }

        private fun log2(x: Double) = ln(x) / ln(2.0)
    }
}
