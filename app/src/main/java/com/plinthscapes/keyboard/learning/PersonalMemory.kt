/*
 * Plinthscapes Keyboard - personal learning memory.
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * Pure Kotlin (no Android classes), so it can be unit tested on the laptop.
 * Keeps statistics: words, 2-, 3- and 4-word sequences, picks, rejections and
 * "typed X but kept Y" corrections, each with a strength that fades over time.
 * The full history lives in the separate typing journal (TypingJournal), from which this memory can be rebuilt.
 * Words pushed out by the size limit go to an archive, never deleted.
 * Next-word probabilities use interpolated Kneser-Ney smoothing (absolute discounting with continuation counts).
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

/** One row of the stats screen: [count] = times typed (in total, or in one kind of app), [lately] = fading strength. */
data class WordStat(val word: String, val count: Int, val lately: Double, val lastSeconds: Long)
data class PhraseStat(val phrase: String, val lately: Double)
class MemorySummary(val learnedWords: Int, val wordsTyped: Long, val perGroup: LongArray, val phrases: Int, val archived: Int, val blocked: Int)

/**
 * The ranking weights. They start at hand-picked values and are then tuned every night from the user's own
 * typing by SelfTuner (kept only when they beat the current ones on the last two weeks).
 */
data class RankingParams(
    val wUses: Double = 0.25,
    val wContext: Double = 1.5,
    val wGroup: Double = 0.3,
    val wPicks: Double = 0.15,
    val rejectBase: Double = 0.5,
    val undoneBase: Double = 0.15,
    val maxMultiplier: Double = 4.0,
    /** Cap on the boost for a word that would replace what was typed (keeps autocorrect from getting over-eager). */
    val maxCorrectionBoost: Double = 2.0,
) {
    fun encode(): String = listOf(wUses, wContext, wGroup, wPicks, rejectBase, undoneBase, maxMultiplier, maxCorrectionBoost).joinToString(",")

    companion object {
        fun decode(s: String?): RankingParams? = try {
            val v = s!!.split(',').map { it.toDouble() }
            RankingParams(v[0], v[1], v[2], v[3], v[4], v[5], v[6], v.getOrElse(7) { 2.0 })
        } catch (e: Exception) { null }
    }
}

/** A word moved out of the active memory by the size limit; if used again it comes back with its total count and spelling. */
class ArchivedWord(val display: String, val total: Int, val lastSeconds: Long)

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
    /** Words pushed out by [maxWords]: kept forever, restored when used again. */
    private val archive = HashMap<String, ArchivedWord>()
    /** Kneser-Ney helpers, rebuilt from [sequences]: distinct words after a context, distinct contexts before a word. */
    private val followTypes = HashMap<String, Int>()
    private val precedeTypes = HashMap<String, Int>()
    private var bigramTypes = 0
    /** Speed indexes: word keys in order (for prefix look-ups) and the words seen after each word. */
    private val sortedKeys = java.util.TreeSet<String>()
    private val followers = HashMap<String, HashSet<String>>()

    private fun entryFor(key: String, display: String): WordEntry = words.getOrPut(key) { sortedKeys.add(key); WordEntry(display) }
    private fun removeWord(key: String): WordEntry? = words.remove(key)?.also { sortedKeys.remove(key) }

    @Volatile var params = RankingParams()

    private class Recent(val key: String, val seqKeys: List<String>, val ctxKeys: List<String>, val seconds: Long,
                         val group: Int, val capitalised: Boolean, val lower: Boolean)
    private val recent = ArrayDeque<Recent>()

    @Volatile var changeCount = 0L
        private set

    /** Goes up whenever a word is blocked/unblocked or everything is replaced, so caches (swipe) rebuild at once. */
    @Volatile var blockGeneration = 0L
        private set

    /** Kneser-Ney back-off mass per context, kept for a minute (one key press asks for the same contexts many times). */
    private val backoffCache = HashMap<String, DoubleArray>()

    val wordCount: Int @Synchronized get() = words.size
    val sequenceCount: Int @Synchronized get() = sequences.size
    val archivedCount: Int @Synchronized get() = archive.size

    // ------------------------------------------------------------------ learning

    /**
     * Learn one committed word.
     * @param prev1 the word just before it (null at the start of a sentence or field)
     * @param prev2 the word before prev1
     * @param startOfSentence true if the word starts a sentence (its capital letter then tells us nothing)
     */
    @Synchronized
    fun learnWord(word: String, prev1: String?, prev2: String?, group: AppGroup, startOfSentence: Boolean, nowSeconds: Long,
                  prev3: String? = null) {
        val clean = cleanWord(word) ?: return
        val key = keyOf(clean)
        val entry = words[key] ?: entryFor(key, clean).also { e -> archive.remove(key)?.let { a -> e.total = a.total; e.display = a.display } }
        entry.uses.add(1.0, nowSeconds, halfLifeSeconds)
        entry.total++
        entry.perGroup[group.ordinal]++
        var capitalised = false; var lower = false
        if (!startOfSentence) {
            if (clean[0].isUpperCase() && clean.drop(1).any { it.isLowerCase() }) { entry.capitalisedMidSentence++; capitalised = true }
            else if (clean == clean.lowercase(Locale.ROOT)) { entry.lowerMidSentence++; lower = true }
        }
        entry.display = when {
            entry.capitalisedMidSentence > entry.lowerMidSentence -> clean.replaceFirstChar { it.uppercaseChar() }
            entry.lowerMidSentence > 0 -> clean.lowercase(Locale.ROOT)
            else -> entry.display
        }
        if (clean.any { it.isUpperCase() } && clean.drop(1).any { it.isUpperCase() } && !startOfSentence) entry.display = clean // e.g. "GST", "ShreeRam"

        val seqKeys = ArrayList<String>(3)
        val ctxKeys = ArrayList<String>(3)
        val p1 = prev1?.let { cleanWord(it) }?.let { keyOf(it) }
        val p2 = prev2?.let { cleanWord(it) }?.let { keyOf(it) }
        val p3 = prev3?.let { cleanWord(it) }?.let { keyOf(it) }
        if (p1 != null) {
            seqKeys += p1 + SEP + key; ctxKeys += p1
            if (p2 != null) {
                seqKeys += p2 + SEP + p1 + SEP + key; ctxKeys += p2 + SEP + p1
                if (p3 != null) { seqKeys += p3 + SEP + p2 + SEP + p1 + SEP + key; ctxKeys += p3 + SEP + p2 + SEP + p1 }
            }
        }
        seqKeys.forEach { k ->
            val s = sequences[k]
            if (s == null) { sequences[k] = Strength().also { it.add(1.0, nowSeconds, halfLifeSeconds) }; typeAdded(k) }
            else s.add(1.0, nowSeconds, halfLifeSeconds)
        }
        ctxKeys.forEach { followTotals.getOrPut(it) { Strength() }.add(1.0, nowSeconds, halfLifeSeconds); backoffCache.remove(it) }

        recent.addLast(Recent(key, seqKeys, ctxKeys, nowSeconds, group.ordinal, capitalised, lower))
        while (recent.size > 30) recent.removeFirst()
        changeCount++
        // normal clean-up runs when the keyboard closes (pruneIfNeeded); this is only a safety net
        if (words.size > maxWords * 3 / 2 || sequences.size > maxSequences * 3 / 2) prune(nowSeconds)
    }

    /** The user tapped this suggestion. */
    @Synchronized
    fun onPicked(word: String, nowSeconds: Long) {
        val clean = cleanWord(word) ?: return
        val entry = entryFor(keyOf(clean), clean)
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
        val entry = entryFor(keyOf(t), t)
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
            if (r.group in e.perGroup.indices) e.perGroup[r.group] = max(0, e.perGroup[r.group] - 1)
            if (r.capitalised) e.capitalisedMidSentence = max(0, e.capitalisedMidSentence - 1)
            if (r.lower) e.lowerMidSentence = max(0, e.lowerMidSentence - 1)
            if (e.total == 0 && e.picks.value <= 0.0 && !e.blocked) removeWord(key)
        }
        r.ctxKeys.forEach { backoffCache.remove(it) }
        r.seqKeys.forEach { k -> sequences[k]?.let { s -> s.add(-1.0, nowSeconds, halfLifeSeconds); if (s.value <= 0.01) { sequences.remove(k); typeRemoved(k) } } }
        r.ctxKeys.forEach { k -> followTotals[k]?.let { s -> s.add(-1.0, nowSeconds, halfLifeSeconds); if (s.value <= 0.01) followTotals.remove(k) } }
        return true
    }

    @Synchronized
    fun setBlocked(word: String, blocked: Boolean) {
        val clean = cleanWord(word) ?: return
        entryFor(keyOf(clean), clean).blocked = blocked
        changeCount++
        blockGeneration++
    }

    /** Marks the memory as changed so it is saved (e.g. after a restore). */
    @Synchronized
    fun markChanged() { changeCount++ }

    @Synchronized
    fun clear() {
        words.clear(); sequences.clear(); followTotals.clear(); corrections.clear(); recent.clear(); archive.clear()
        followTypes.clear(); precedeTypes.clear(); bigramTypes = 0; sortedKeys.clear(); followers.clear()
        backoffCache.clear()
        changeCount++
        blockGeneration++
    }

    /** Newest time anything was learned (seconds), or 0 for an empty memory. */
    @Synchronized
    fun latestSeconds(): Long = words.values.maxOfOrNull { maxOf(it.uses.lastSeconds, it.picks.lastSeconds) } ?: 0L

    // ------------------------------------------------------------------ using what was learned

    /** True if the user has used this word enough that it should never be "corrected" away. */
    @Synchronized
    fun isKnown(word: String): Boolean {
        val e = words[keyOf(word)] ?: return false
        return !e.blocked && e.total >= minUsesToSuggest
    }

    /**
     * Two words typed without the space between them, e.g. "siteupdate" -> "site update": both halves must be words the
     * user has typed at least [minUses] times, and the whole must not be a word they use. Prefers a split they have
     * typed as a pair before. Returns null if there is no good split.
     */
    @Synchronized
    fun splitMissingSpace(typed: String, minUses: Int = 3): String? {
        if (typed.length < 5 || typed.length > 30 || !typed.all { it.isLetter() }) return null
        if ((words[keyOf(typed)]?.total ?: 0) > 0) return null
        var best: String? = null
        var bestScore = 0.0
        for (i in 2..typed.length - 2) {
            val lk = keyOf(typed.substring(0, i))
            val rk = keyOf(typed.substring(i))
            val l = words[lk] ?: continue
            val r = words[rk] ?: continue
            if (l.blocked || r.blocked || l.total < minUses || r.total < minUses) continue
            var score = min(l.total, r.total).toDouble()
            if (sequences.containsKey(lk + SEP + rk)) score *= 3
            if (score > bestScore) {
                bestScore = score
                val left = if (typed[0].isUpperCase()) l.display.replaceFirstChar { it.uppercaseChar() } else l.display
                best = left + " " + r.display
            }
        }
        return best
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
    fun multiplier(word: String, typed: String, prev1: String?, prev2: String?, group: AppGroup, nowSeconds: Long,
                   prev3: String? = null, with: RankingParams = params): Double {
        val p = with
        val key = keyOf(word)
        var m = 1.0
        val e = words[key]
        if (e != null) {
            if (e.blocked) return 0.0
            val uses = e.uses.at(nowSeconds, halfLifeSeconds)
            val context = contextProbability(key, prev1, prev2, nowSeconds, prev3)
            val groupShare = if (e.total > 0) e.perGroup[group.ordinal].toDouble() / e.total else 0.0
            m += p.wUses * log2(1 + uses)
            m += p.wContext * context
            m += p.wGroup * groupShare * min(1.0, uses / 5.0)
            m += p.wPicks * log2(1 + e.picks.at(nowSeconds, halfLifeSeconds))
            m *= p.rejectBase.pow(e.rejects.at(nowSeconds, rejectHalfLifeSeconds))
        }
        if (typed.isNotEmpty()) {
            val undone = corrections[keyOf(typed) + SEP + key]?.at(nowSeconds, rejectHalfLifeSeconds) ?: 0.0
            if (undone > 0) m *= p.undoneBase.pow(undone)
        }
        // a word that would replace what was typed gets a smaller boost, so autocorrect is not pushed too hard
        if (typed.isNotEmpty() && m > p.maxCorrectionBoost && keyOf(typed) != key) m = p.maxCorrectionBoost
        return m.coerceIn(0.0, p.maxMultiplier)
    }

    /**
     * Learned words that start with [prefix] (case is ignored), best first.
     * The strength mixes how often and how recently the word was used and how well it fits after prev1/prev2.
     */
    @Synchronized
    fun completions(prefix: String, prev1: String?, prev2: String?, group: AppGroup, nowSeconds: Long, limit: Int,
                    prev3: String? = null): List<Ranked> {
        if (prefix.isEmpty()) return emptyList()
        val p = keyOf(prefix)
        val out = ArrayList<Ranked>()
        for (key in sortedKeys.subSet(p, true, p + '\uffff', false)) {
            val e = words[key] ?: continue
            if (e.blocked || e.total < minUsesToSuggest) continue
            out += Ranked(e.display, score(key, e, prev1, prev2, group, nowSeconds, prev3))
        }
        return out.sortedByDescending { it.strength }.take(limit)
    }

    /** What the user usually types next after prev1 (and prev2), best first. */
    @Synchronized
    fun nextWords(prev1: String?, prev2: String?, group: AppGroup, nowSeconds: Long, limit: Int, prev3: String? = null): List<Ranked> {
        val p1 = prev1?.let { cleanWord(it) }?.let { keyOf(it) } ?: return emptyList()
        val out = HashMap<String, Double>()
        for (rest in followers[p1] ?: return emptyList()) {
            val s = sequences[p1 + SEP + rest] ?: continue
            val e = words[rest] ?: continue
            // a known word (not a one-off typo) seen after prev1 at least about once recently
            if (e.blocked || e.total < minUsesToSuggest || s.at(nowSeconds, halfLifeSeconds) < 0.9) continue
            out[rest] = score(rest, e, prev1, prev2, group, nowSeconds, prev3)
        }
        return out.entries.sortedByDescending { it.value }.take(limit).map { Ranked(words[it.key]!!.display, it.value) }
    }

    /**
     * A two-word phrase the user very often types after prev1 (e.g. "visit at" -> "Ayapakkam tomorrow"), or null.
     * Both steps must be strong habits: each seen at least about 3 times recently and chosen more than half the time.
     */
    @Synchronized
    fun phraseAfter(prev1: String?, prev2: String?, group: AppGroup, nowSeconds: Long): String? {
        val p1 = prev1?.let { cleanWord(it) }?.let { keyOf(it) } ?: return null
        fun strongNext(ctx: String, ctxKey: String): String? {
            val total = followTotals[ctxKey]?.at(nowSeconds, halfLifeSeconds) ?: return null
            if (total < 3.0) return null
            var best: String? = null; var bestC = 0.0
            for (w in followers[ctx] ?: return null) {
                val c = sequences[ctxKey + SEP + w]?.at(nowSeconds, halfLifeSeconds) ?: continue
                if (c > bestC) { bestC = c; best = w }
            }
            val e = best?.let { words[it] } ?: return null
            return if (!e.blocked && bestC >= 3.0 && bestC / total > 0.5) best else null
        }
        val w1 = strongNext(p1, p1) ?: return null
        // second word: after "p1 w1" (3-word sequence), counted through followTotals of that context
        val ctx2 = p1 + SEP + w1
        val total2 = followTotals[ctx2]?.at(nowSeconds, halfLifeSeconds) ?: return null
        if (total2 < 3.0) return null
        var w2: String? = null; var c2 = 0.0
        for (w in followers[w1] ?: return null) {
            val c = sequences[ctx2 + SEP + w]?.at(nowSeconds, halfLifeSeconds) ?: continue
            if (c > c2) { c2 = c; w2 = w }
        }
        val e2 = w2?.let { words[it] } ?: return null
        if (e2.blocked || c2 < 3.0 || c2 / total2 <= 0.5) return null
        return words[w1]!!.display + " " + e2.display
    }

    /** Strength of a learned word for the memory's own suggestions; uses the same tuned weights as [multiplier]. */
    private fun score(key: String, e: WordEntry, prev1: String?, prev2: String?, group: AppGroup, nowSeconds: Long, prev3: String? = null): Double {
        val p = params
        val uses = e.uses.at(nowSeconds, halfLifeSeconds)
        val ctx = contextProbability(key, prev1, prev2, nowSeconds, prev3)
        val groupShare = if (e.total > 0) e.perGroup[group.ordinal].toDouble() / e.total else 0.0
        val s = (p.wUses * log2(1 + uses) + p.wContext * ctx + p.wGroup * groupShare * min(1.0, uses / 5.0) + p.wPicks * log2(1 + e.picks.at(nowSeconds, halfLifeSeconds)))
        return s * p.rejectBase.pow(e.rejects.at(nowSeconds, rejectHalfLifeSeconds))
    }

    /**
     * Probability that [key] follows the previous words, 0..1, by interpolated Kneser-Ney:
     * P(w | ctx) = max(c(ctx w) - D, 0) / c(ctx) + lambda(ctx) * P(w | shorter ctx),
     * bottoming out in the continuation probability N1+(. w) / N1+(. .). Counts are the fading strengths.
     * lambda(ctx) = 1 - sum over followers of max(c - D, 0) / c(ctx): exactly the mass the discount took away
     * (faded counts below D give up only what they have; pruned sequences give all theirs), so each level sums to 1.
     * Returns 0 when there is no previous word (no context, no bonus).
     */
    private fun contextProbability(key: String, prev1: String?, prev2: String?, nowSeconds: Long, prev3: String? = null): Double {
        val p1 = prev1?.let { cleanWord(it) }?.let { keyOf(it) } ?: return 0.0
        val p2 = prev2?.let { cleanWord(it) }?.let { keyOf(it) }
        val p3 = if (p2 == null) null else prev3?.let { cleanWord(it) }?.let { keyOf(it) }
        val contexts = buildList {
            add(p1)
            if (p2 != null) add(p2 + SEP + p1)
            if (p3 != null) add(p3 + SEP + p2 + SEP + p1)
        }
        var prob = if (bigramTypes > 0) (precedeTypes[key] ?: 0).toDouble() / bigramTypes else 0.0
        for (ctx in contexts) { // shortest context first, each level interpolates with the one below
            val total = followTotals[ctx]?.at(nowSeconds, halfLifeSeconds) ?: 0.0
            if (total <= 0.0) continue
            val c = sequences[ctx + SEP + key]?.at(nowSeconds, halfLifeSeconds) ?: 0.0
            val kept = keptMass(ctx, p1, nowSeconds)
            val lambda = (1.0 - kept / total).coerceIn(0.0, 1.0)
            prob = max(c - DISCOUNT, 0.0) / total + lambda * prob
        }
        return prob.coerceIn(0.0, 1.0)
    }

    /**
     * Sum of max(c - D, 0) over the words seen after [ctx]. Words after a longer context are always also seen after
     * its last word ([last]), so the followers of [last] cover every context level. Cached for a minute.
     */
    private fun keptMass(ctx: String, last: String, nowSeconds: Long): Double {
        backoffCache[ctx]?.let { if (nowSeconds - it[0].toLong() in 0..59) return it[1] }
        var sum = 0.0
        followers[last]?.forEach { w ->
            val c = sequences[ctx + SEP + w]?.at(nowSeconds, halfLifeSeconds) ?: return@forEach
            if (c > DISCOUNT) sum += c - DISCOUNT
        }
        if (backoffCache.size > 4000) backoffCache.clear()
        backoffCache[ctx] = doubleArrayOf(nowSeconds.toDouble(), sum)
        return sum
    }

    private fun contextOf(seqKey: String): String = seqKey.substringBeforeLast(SEP)

    private fun typeAdded(seqKey: String) {
        val ctx = contextOf(seqKey)
        followTypes[ctx] = (followTypes[ctx] ?: 0) + 1
        if (ctx.indexOf(SEP) < 0) { // a 2-word sequence: one more distinct word before this word
            val w = seqKey.substringAfterLast(SEP)
            followers.getOrPut(ctx) { HashSet() }.add(w)
            precedeTypes[w] = (precedeTypes[w] ?: 0) + 1
            bigramTypes++
        }
    }

    private fun typeRemoved(seqKey: String) {
        val ctx = contextOf(seqKey)
        followTypes[ctx] = ((followTypes[ctx] ?: 1) - 1).also { if (it <= 0) followTypes.remove(ctx) }
        if (ctx.indexOf(SEP) < 0) {
            val w = seqKey.substringAfterLast(SEP)
            followers[ctx]?.let { f -> f.remove(w); if (f.isEmpty()) followers.remove(ctx) }
            val n = (precedeTypes[w] ?: 1) - 1
            if (n <= 0) precedeTypes.remove(w) else precedeTypes[w] = n
            bigramTypes = max(0, bigramTypes - 1)
        }
    }

    private fun rebuildTypeCounts() {
        followTypes.clear(); precedeTypes.clear(); bigramTypes = 0; followers.clear()
        sequences.keys.forEach { typeAdded(it) }
    }

    // ------------------------------------------------------------------ housekeeping

    /** Drop the faintest memories when the store gets big. Blocked words are kept. */
    @Synchronized
    fun pruneIfNeeded(nowSeconds: Long): Boolean {
        if (words.size <= maxWords && sequences.size <= maxSequences && nowSeconds - lastFaintSweep < 7 * 24 * 3600) return false
        prune(nowSeconds); return true
    }
    private var lastFaintSweep = 0L

    @Synchronized
    fun prune(nowSeconds: Long) {
        // sequences that have faded to almost nothing leave the active memory (the journal still has them),
        // so the Kneser-Ney type counts fade along with the strengths
        if (nowSeconds - lastFaintSweep >= 7 * 24 * 3600) {
            lastFaintSweep = nowSeconds
            val faint = sequences.entries.filter { it.value.at(nowSeconds, halfLifeSeconds) < 0.02 }.map { it.key }
            faint.forEach { sequences.remove(it); typeRemoved(it) }
            followTotals.entries.removeAll { it.value.at(nowSeconds, halfLifeSeconds) < 0.02 }
        }
        if (words.size > maxWords) {
            val drop = words.entries.filter { !it.value.blocked }
                .sortedBy { it.value.uses.at(nowSeconds, halfLifeSeconds) + it.value.picks.at(nowSeconds, halfLifeSeconds) }
                .take(words.size - (maxWords * 9 / 10)).map { it.key }
            drop.forEach { k -> removeWord(k)?.let { e -> archive[k] = ArchivedWord(e.display, e.total, e.uses.lastSeconds) } }
        }
        if (sequences.size > maxSequences) {
            // faint sequences leave the active memory; they stay in the typing journal and can be rebuilt from it
            val drop = sequences.entries.sortedBy { it.value.at(nowSeconds, halfLifeSeconds) }
                .take(sequences.size - (maxSequences * 9 / 10)).map { it.key }
            drop.forEach { sequences.remove(it); typeRemoved(it) }
        }
        corrections.entries.removeAll { it.value.at(nowSeconds, rejectHalfLifeSeconds) < 0.05 }
        backoffCache.clear()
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

    // ------------------------------------------------------------------ statistics (the "My typing stats" screen)

    /** How the word list on the stats screen is ordered. */
    enum class StatOrder { ALL_TIME, LATELY }

    /**
     * Learned words with their counts, for the stats screen. [ALL_TIME] orders by how many times the word was typed in
     * total, [LATELY] by the fading strength (what the user types most these weeks). [group] limits to one kind of app.
     * [startsWith] filters by the start of the word (search). Blocked words are left out. Archived words count too.
     */
    @Synchronized
    fun wordStats(nowSeconds: Long, limit: Int, order: StatOrder, group: AppGroup? = null, startsWith: String = ""): List<WordStat> {
        val prefix = startsWith.trim().lowercase(Locale.ROOT)
        val out = ArrayList<WordStat>()
        for ((key, e) in words) {
            if (e.blocked || e.total <= 0 || !key.startsWith(prefix)) continue
            val inGroup = if (group == null) e.total else e.perGroup[group.ordinal]
            if (inGroup <= 0) continue
            out += WordStat(e.display, inGroup, e.uses.at(nowSeconds, halfLifeSeconds), e.uses.lastSeconds)
        }
        if (group == null && order == StatOrder.ALL_TIME) for ((key, a) in archive) {
            if (a.total > 0 && key.startsWith(prefix)) out += WordStat(a.display, a.total, 0.0, a.lastSeconds)
        }
        val sorted = when (order) {
            StatOrder.ALL_TIME -> out.sortedWith(compareByDescending<WordStat> { it.count }.thenByDescending { it.lately })
            StatOrder.LATELY -> out.filter { it.lately >= 0.5 }.sortedWith(compareByDescending<WordStat> { it.lately }.thenByDescending { it.count })
        }
        return sorted.take(limit)
    }

    /** The two- and three-word phrases typed most these weeks (fading strength), e.g. "site visit", "call me". */
    @Synchronized
    fun topPhrases(nowSeconds: Long, limit: Int, words3: Boolean = false): List<PhraseStat> {
        val parts = if (words3) 3 else 2
        val out = ArrayList<PhraseStat>()
        for ((k, s) in sequences) {
            val keys = k.split(SEP)
            if (keys.size != parts) continue
            val es = keys.mapNotNull { words[it] }
            if (es.size != parts || es.any { it.blocked }) continue
            val v = s.at(nowSeconds, halfLifeSeconds)
            if (v >= 1.5) out += PhraseStat(es.joinToString(" ") { it.display }, v)
        }
        return out.sortedByDescending { it.lately }.take(limit)
    }

    /** Totals for the top of the stats screen. */
    @Synchronized
    fun summary(): MemorySummary = MemorySummary(
        learnedWords = words.values.count { !it.blocked && it.total > 0 },
        wordsTyped = words.values.sumOf { it.total.toLong() } + archive.values.sumOf { it.total.toLong() },
        perGroup = LongArray(AppGroup.entries.size) { g -> words.values.sumOf { it.perGroup[g].toLong() } },
        phrases = sequences.size,
        archived = archive.size,
        blocked = words.values.count { it.blocked },
    )

    // ------------------------------------------------------------------ saving

    /** The whole memory as bytes (not compressed), taken quickly under the lock; compress/encrypt afterwards. */
    @Synchronized
    fun snapshotBytes(): ByteArray {
        val b = java.io.ByteArrayOutputStream(1 shl 16)
        DataOutputStream(b).use { writeTo(it) }
        return b.toByteArray()
    }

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
        // version 2: the archive
        out.writeInt(archive.size)
        for ((k, a) in archive) { out.writeUTF(k); out.writeUTF(a.display); out.writeInt(a.total); out.writeLong(a.lastSeconds) }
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
            words[k] = e; sortedKeys.add(k)
        }
        readMap(input, sequences); readMap(input, followTotals); readMap(input, corrections)
        if (version >= 2) repeat(input.readInt()) {
            val k = input.readUTF(); archive[k] = ArchivedWord(input.readUTF(), input.readInt(), input.readLong())
        }
        rebuildTypeCounts()
        changeCount = 0
        blockGeneration++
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
        private const val VERSION = 2
        /** Kneser-Ney discount. */
        private const val DISCOUNT = 0.75

        fun keyOf(word: String): String = word.lowercase(Locale.ROOT)

        /** How the keyboard applies a multiplier to a suggestion score (negative scores are divided). Also used by the tuning. */
        fun adjustScore(score: Double, m: Double): Double = if (score >= 0) score * m else score / m.coerceAtLeast(0.05)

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
