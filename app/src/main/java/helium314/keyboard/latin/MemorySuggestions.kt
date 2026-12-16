/*
 * Plinthscapes Keyboard - uses the personal memory to re-rank and add suggestions.
 * SPDX-License-Identifier: GPL-3.0-only
 */
package helium314.keyboard.latin

import com.plinthscapes.keyboard.learning.AppGroup
import com.plinthscapes.keyboard.learning.PersonalMemory
import com.plinthscapes.keyboard.learning.PlinthscapesLearning
import helium314.keyboard.latin.SuggestedWords.SuggestedWordInfo
import helium314.keyboard.latin.common.ComposedData
import helium314.keyboard.latin.dictionary.Dictionary
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.settings.SettingsValuesForSuggestion
import helium314.keyboard.latin.utils.SuggestionResults
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

object MemorySuggestions {
    const val TYPE_PLINTHSCAPES_MEMORY = "plinthscapes_memory"
    private const val DEFAULT_COMPLETION_SCORE = 600_000
    private const val DEFAULT_PREDICTION_SCORE = 400

    /** Source of suggestions that come only from the personal memory. */
    class MemoryDictionary(locale: Locale?) : Dictionary(TYPE_PLINTHSCAPES_MEMORY, locale) {
        override fun getSuggestions(
            composedData: ComposedData, ngramContext: NgramContext, proximityInfoHandle: Long,
            settingsValuesForSuggestion: SettingsValuesForSuggestion, sessionId: Int, weightForLocale: Float,
            inOutWeightOfLangModelVsSpatialModel: FloatArray
        ): ArrayList<SuggestedWordInfo>? = null

        override fun isInDictionary(word: String): Boolean = PlinthscapesLearning.memory.isKnown(word)
    }

    private val dictionaries = ConcurrentHashMap<String, MemoryDictionary>()
    private fun dictionaryFor(locale: Locale?) = dictionaries.getOrPut(locale?.toLanguageTag() ?: "") { MemoryDictionary(locale) }

    fun isActive(): Boolean = PlinthscapesLearning.isReady && Settings.getValues().mPlinthscapesMemoryEnabled

    /** Learning also needs the field to allow it (no incognito, no password, no "do not learn" flag from the app). */
    fun canLearn(): Boolean = isActive() && !Settings.getValues().mIncognitoModeEnabled
            && Settings.getValues().mInputAttributes.mIsGeneralTextInput // not email-address, link or password fields

    fun currentGroup(): AppGroup = AppGroup.forPackage(Settings.getValues().mInputAttributes.mTargetApplicationPackageName)

    /** prev1 = word just before the cursor, prev2 = the one before; null at a sentence start. */
    fun previousWords(ngramContext: NgramContext): Pair<String?, String?> {
        val p1 = if (ngramContext.isNthPrevWordBeginningOfSentence(1)) null else ngramContext.getNthPrevWord(1)?.toString()
        val p2 = if (p1 == null || ngramContext.isNthPrevWordBeginningOfSentence(2)) null else ngramContext.getNthPrevWord(2)?.toString()
        return p1 to p2
    }

    /**
     * Re-rank [results] with what the user has typed before, and add learned words the dictionaries did not offer.
     * Runs on every keypress, so it only does map look-ups and one pass over the learned words.
     */
    fun apply(results: SuggestionResults, composedData: ComposedData, ngramContext: NgramContext, locale: Locale?) {
        if (!isActive()) return
        val memory = PlinthscapesLearning.memory
        val typed = composedData.mTypedWord
        val (prev1, prev2) = previousWords(ngramContext)
        val group = currentGroup()
        val now = PlinthscapesLearning.nowSeconds()

        val out = ArrayList<SuggestedWordInfo>(results.size + 4)
        val present = HashSet<String>()
        var reference = 0
        for (info in results) {
            if (info.mScore > reference && info.mWord != typed) reference = info.mScore
            present += PersonalMemory.keyOf(info.mWord)
            val m = memory.multiplier(info.mWord, typed, prev1, prev2, group, now)
            if (m == 0.0) continue // the user blocked this word
            out += if (m == 1.0) info else withScore(info, adjust(info.mScore, m))
        }

        if (!composedData.mIsBatchMode) {
            val prevContext = ngramContext.extractPrevWordsContext()
            val source = dictionaryFor(locale)
            if (typed.isNotEmpty()) {
                val base = if (reference > 0) reference else DEFAULT_COMPLETION_SCORE
                val typedKey = PersonalMemory.keyOf(typed)
                for (r in memory.completions(typed, prev1, prev2, group, now, 3)) {
                    val key = PersonalMemory.keyOf(r.word)
                    if (key in present) continue
                    present += key
                    val exact = key == typedKey
                    val factor = (0.6 + r.strength).coerceIn(if (exact) 1.05 else 0.6, 1.3)
                    val kind = if (exact) SuggestedWordInfo.KIND_CORRECTION or SuggestedWordInfo.KIND_FLAG_EXACT_MATCH
                               else SuggestedWordInfo.KIND_COMPLETION
                    out += SuggestedWordInfo(r.word, prevContext, (base * factor).toInt(), kind, source,
                        SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
                }
            } else if (prev1 != null) {
                val base = if (reference > 0) reference else DEFAULT_PREDICTION_SCORE
                for (r in memory.nextWords(prev1, prev2, group, now, 3)) {
                    val key = PersonalMemory.keyOf(r.word)
                    if (key in present) continue
                    present += key
                    val factor = (0.6 + r.strength).coerceIn(0.6, 1.3)
                    out += SuggestedWordInfo(r.word, prevContext, (base * factor).toInt(), SuggestedWordInfo.KIND_PREDICTION,
                        source, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
                }
            }
        }
        results.clear()
        out.forEach { results.add(it) }
    }

    private fun adjust(score: Int, m: Double): Int {
        val v = if (score >= 0) score * m else score / m.coerceAtLeast(0.05)
        return v.coerceIn(Int.MIN_VALUE.toDouble() + 1, SuggestedWordInfo.MAX_SCORE.toDouble() - 1).toInt()
    }

    private fun withScore(info: SuggestedWordInfo, score: Int) = SuggestedWordInfo(
        info.mWord, info.mPrevWordsContext, score, info.mKindAndFlags, info.mSourceDict,
        info.mIndexOfTouchPointOfSecondWord, info.mAutoCommitFirstWordConfidence
    )

    // ---------------------------------------------------------------- learning hooks

    fun onWordsCommitted(words: List<String>, ngramContext: NgramContext, wasAutoCapitalized: Boolean) {
        if (!canLearn()) return
        val group = currentGroup()
        val now = PlinthscapesLearning.nowSeconds()
        var (prev1, prev2) = previousWords(ngramContext)
        var startOfSentence = wasAutoCapitalized || ngramContext.isBeginningOfSentenceContext
        for (w in words) {
            PlinthscapesLearning.memory.learnWord(w, prev1, prev2, group, startOfSentence, now)
            prev2 = prev1; prev1 = w; startOfSentence = false
        }
        PlinthscapesLearning.scheduleSave()
    }

    fun onSuggestionPicked(word: String) {
        if (!canLearn() || word.isEmpty()) return
        PlinthscapesLearning.memory.onPicked(word, PlinthscapesLearning.nowSeconds())
        PlinthscapesLearning.scheduleSave()
    }

    fun onCorrectionUndone(typed: String, corrected: String) {
        if (!canLearn()) return
        PlinthscapesLearning.memory.onCorrectionUndone(typed, corrected, PlinthscapesLearning.nowSeconds())
        PlinthscapesLearning.scheduleSave()
    }

    fun onWordDeleted(word: String) {
        if (!canLearn()) return
        PlinthscapesLearning.memory.onWordDeleted(word, PlinthscapesLearning.nowSeconds())
        PlinthscapesLearning.scheduleSave()
    }
}
