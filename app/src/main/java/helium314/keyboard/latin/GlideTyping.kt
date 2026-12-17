/*
 * Plinthscapes Keyboard - built-in open swipe typing (no Google library needed).
 * SPDX-License-Identifier: GPL-3.0-only
 */
package helium314.keyboard.latin

import com.plinthscapes.keyboard.glide.GlideDecoder
import com.plinthscapes.keyboard.glide.GlideKey
import com.plinthscapes.keyboard.glide.GlideWord
import com.plinthscapes.keyboard.learning.PlinthscapesLearning
import com.plinthscapes.keyboard.words.WordPack
import helium314.keyboard.keyboard.Keyboard
import helium314.keyboard.latin.SuggestedWords.SuggestedWordInfo
import helium314.keyboard.latin.common.ComposedData
import helium314.keyboard.latin.dictionary.Dictionary
import helium314.keyboard.latin.utils.JniUtils
import helium314.keyboard.latin.utils.Log
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.ln

object GlideTyping {
    private const val TAG = "GlideTyping"
    /** Most common words kept for swiping, per language. */
    private const val MAX_WORDS = 60_000

    private val loader = Executors.newSingleThreadExecutor { r -> Thread(r, "ps-glide").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    private val wordLists = ConcurrentHashMap<String, List<GlideWord>>()
    private val loading = ConcurrentHashMap.newKeySet<String>()

    @Volatile private var mainDecoder: Triple<String, Int, GlideDecoder>? = null // locale, layout signature, decoder
    private class Personal(val signature: Int, val changeCount: Long, val blockGeneration: Long, val decoder: GlideDecoder)
    @Volatile private var personalDecoder: Personal? = null

    /** Drop the swipe words built from the personal memory (after forget/restore). */
    fun invalidatePersonal() { personalDecoder = null }

    /** Word lists are kept per language and per Tanglish setting (turning Tanglish off removes its swipe words). */
    private fun listKey(tag: String) = tag + if (helium314.keyboard.latin.settings.Settings.getValues()?.mPlinthscapesTanglish != false) "|t" else ""


    /** Our own swipe typing is used whenever Google's closed gesture library is not installed. */
    @JvmStatic fun isBuiltIn(): Boolean = !JniUtils.sHaveGestureLib

    /** Swipe typing can be offered: always (built-in), or with Google's library if the user added it. */
    @JvmStatic fun isAvailable(): Boolean = true

    /** Start reading the dictionary words in the background so the first swipe is quick. */
    fun prepare(locale: Locale, mainDict: Dictionary?) {
        if (!isBuiltIn() || mainDict == null) return
        val tag = locale.toLanguageTag()
        val key = listKey(tag)
        val withTanglish = key.endsWith("|t")
        if (wordLists.containsKey(key) || !loading.add(key)) return
        loader.execute {
            try {
                val all = ArrayList<GlideWord>(100_000)
                mainDict.forEachWord { w, p -> if (w.length in 2..30 && p > 0) all += GlideWord(w, p) }
                all.sortByDescending { it.frequency }
                val seen = HashSet<String>()
                val top = all.filter { seen.add(it.word.lowercase(locale)) }.take(MAX_WORDS) +
                    // Plinthscapes construction word pack, swipeable from day one
                    WordPack.all().filter { seen.add(it.lowercase(locale)) }.map { GlideWord(it, 150) } +
                    // everyday Tanglish chat words (Latin letters), only while Tanglish is on
                    (if (withTanglish) com.plinthscapes.keyboard.words.TanglishPack.chatWords() else emptyList())
                        .filter { seen.add(it.lowercase(locale)) }.map { GlideWord(it, 120) }
                wordLists[key] = top
                Log.i(TAG, "loaded ${top.size} swipe words for $key")
            } catch (e: Throwable) {
                Log.w(TAG, "could not load swipe words", e)
            } finally {
                loading.remove(key)
            }
        }
    }

    private fun keysOf(keyboard: Keyboard): List<GlideKey> = keyboard.sortedKeys.mapNotNull { k ->
        val code = k.code
        if (code <= 0 || !Character.isLetter(code) || Character.charCount(code) != 1) return@mapNotNull null
        GlideKey(code.toChar().lowercaseChar(), k.x + k.width / 2f, k.y + k.height / 2f, k.width.toFloat(), k.height.toFloat())
    }

    /** Words for a swipe, best first, as suggestions from [source] (the main dictionary of the language). */
    fun suggest(composedData: ComposedData, ngramContext: NgramContext, keyboard: Keyboard, locale: Locale, source: Dictionary): List<SuggestedWordInfo> {
        val pointers = composedData.mInputPointers
        val n = pointers.pointerSize
        if (n < 2) return emptyList()
        val keys = keysOf(keyboard)
        if (keys.size < 10) return emptyList()
        val signature = keys.hashCode()
        val tag = listKey(locale.toLanguageTag())

        val main = mainDecoder?.takeIf { it.first == tag && it.second == signature }?.third ?: run {
            val words = wordLists[tag] ?: return@run null
            GlideDecoder(keys, words).also { mainDecoder = Triple(tag, signature, it) }
        }
        val memory = PlinthscapesLearning.memory
        val personal = if (!MemorySuggestions.isActive()) null else
            personalDecoder?.takeIf { it.signature == signature && it.blockGeneration == memory.blockGeneration &&
                kotlin.math.abs(memory.changeCount - it.changeCount) < 25 }?.decoder ?: run {
                // the word list and the counters it belongs to are read together
                val (words, changes, blocks) = synchronized(memory) {
                    Triple(memory.knownWords(PlinthscapesLearning.nowSeconds()).map { GlideWord(it.first, it.second) }, memory.changeCount, memory.blockGeneration)
                }
                GlideDecoder(keys, words).also { personalDecoder = Personal(signature, changes, blocks, it) }
            }

        val xsI = pointers.xCoordinates; val ysI = pointers.yCoordinates
        val xs = FloatArray(n) { xsI[it].toFloat() }; val ys = FloatArray(n) { ysI[it].toFloat() }
        val (prev1, prev2) = MemorySuggestions.previousWords(ngramContext)
        val prev3 = MemorySuggestions.thirdPreviousWord(ngramContext)
        val group = MemorySuggestions.currentGroup()
        val now = PlinthscapesLearning.nowSeconds()
        val memoryActive = MemorySuggestions.isActive()
        val prior: (String) -> Double = { w ->
            if (!memoryActive) 0.0 else {
                val m = memory.multiplier(w, "", prev1, prev2, group, now, prev3)
                if (m <= 0.0) -1000.0 else ln(m)
            }
        }
        val gw = PlinthscapesLearning.glideWeights
        val weights = com.plinthscapes.keyboard.glide.GlideScoreWeights(gw.shape, gw.location, gw.freq, gw.prior)
        main?.weights = weights
        personal?.weights = weights
        val results = (main?.decode(xs, ys, n, 12, prior).orEmpty() + personal?.decode(xs, ys, n, 6, prior).orEmpty())
            .groupBy { it.word.lowercase(locale) }.values.map { g -> g.maxBy { it.score } }
            .filterNot { memoryActive && memory.isBlocked(it.word) } // "stop suggesting" is never just a lower score
            .sortedByDescending { it.score }.take(12)
        if (results.isEmpty()) return emptyList()
        // for the typing journal: what was on offer and why, so the nightly tuning can re-weigh it
        helium314.keyboard.keyboard.PersonalTaps.reset()
        MemorySuggestions.lastSwipe = MemorySuggestions.Swipe(results.take(8).map {
            com.plinthscapes.keyboard.learning.JournalCandidate(it.word, it.score, it.shape.toFloat(), it.location.toFloat(),
                it.freq.toFloat(), it.ends.toFloat(), it.prior.toFloat())
        }, System.currentTimeMillis())
        val best = results.first().score
        val prevContext = ngramContext.extractPrevWordsContext()
        return results.map { r ->
            val score = (1_000_000 + (r.score - best) * 40_000).toInt().coerceAtLeast(1)
            SuggestedWordInfo(r.word, prevContext, score, SuggestedWordInfo.KIND_CORRECTION, source,
                SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
        }
    }
}
