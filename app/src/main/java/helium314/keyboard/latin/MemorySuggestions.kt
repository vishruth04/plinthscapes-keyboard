/*
 * Plinthscapes Keyboard - uses the personal memory to re-rank and add suggestions.
 * SPDX-License-Identifier: GPL-3.0-only
 */
package helium314.keyboard.latin

import com.plinthscapes.keyboard.learning.AppGroup
import com.plinthscapes.keyboard.learning.PersonalMemory
import com.plinthscapes.keyboard.learning.PlinthscapesLearning
import com.plinthscapes.keyboard.learning.JournalCandidate
import com.plinthscapes.keyboard.learning.JournalEvent
import com.plinthscapes.keyboard.learning.JournalPrivacy
import com.plinthscapes.keyboard.words.TanglishPack
import com.plinthscapes.keyboard.words.WordPack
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
            && !PlinthscapesLearning.isNeverLearnApp(Settings.getValues().mInputAttributes.mTargetApplicationPackageName)

    fun currentGroup(): AppGroup = AppGroup.forPackage(Settings.getValues().mInputAttributes.mTargetApplicationPackageName)

    /** prev1 = word just before the cursor, prev2 = the one before; null at a sentence start. */
    fun previousWords(ngramContext: NgramContext): Pair<String?, String?> {
        val p1 = if (ngramContext.isNthPrevWordBeginningOfSentence(1)) null else ngramContext.getNthPrevWord(1)?.toString()
        val p2 = if (p1 == null || ngramContext.isNthPrevWordBeginningOfSentence(2)) null else ngramContext.getNthPrevWord(2)?.toString()
        return p1 to p2
    }

    /** The word three back, or null. */
    fun thirdPreviousWord(ngramContext: NgramContext): String? =
        if (ngramContext.prevWordCount < 3 || ngramContext.isNthPrevWordBeginningOfSentence(1) || ngramContext.isNthPrevWordBeginningOfSentence(2)
            || ngramContext.isNthPrevWordBeginningOfSentence(3)) null else ngramContext.getNthPrevWord(3)?.toString()

    // ---------------------------------------------------------------- what was on offer, for the typing journal

    private class Shown(val typed: String, val candidates: List<JournalCandidate>, val millis: Long)
    @Volatile private var lastShown: Shown? = null
    /**
     * What [apply] computed on this thread; it becomes [lastShown] only when the keyboard's own strip query confirms it
     * ([confirmShown], from Suggest), so autocorrect's internal look-ups and the spell checker never overwrite it.
     */
    private val computed = ThreadLocal<Shown?>()
    @Volatile private var pickedWord: String? = null
    @Volatile private var pickedMillis = 0L

    class Swipe(val candidates: List<JournalCandidate>, val millis: Long) { @Volatile var used = false }
    @Volatile var lastSwipe: Swipe? = null

    /** Called just before a suggestion the user tapped is committed. */
    @JvmStatic fun notePick(word: String) { pickedWord = word; pickedMillis = System.currentTimeMillis() }

    /** The strip query that was just made is what the user sees: keep its offer for the journal. */
    @JvmStatic fun confirmShown() {
        val c = computed.get() ?: return
        computed.set(null)
        lastShown = c
        if (c.typed.isNotEmpty()) lastSwipe = null // typing letters after a swipe: that swipe is over
    }

    /** A new text field (or the same field again): nothing on offer from before may be used. */
    @JvmStatic fun resetJournalState() {
        lastShown = null; pickedWord = null; pickedMillis = 0L; lastSwipe = null
        computed.set(null)
        helium314.keyboard.keyboard.PersonalTaps.reset()
    }

    /** "Stop suggesting this word": blocks it, journals the choice (so a rebuild keeps it) and refreshes swipe. */
    fun blockWord(word: String) {
        synchronized(PlinthscapesLearning.memory) {
            PlinthscapesLearning.memory.setBlocked(word, true)
            PlinthscapesLearning.record(JournalEvent(PlinthscapesLearning.nowSeconds(), JournalEvent.BLOCK, AppGroup.OTHER.ordinal,
                emptyList(), JournalPrivacy.mask(word), ""))
        }
        PlinthscapesLearning.scheduleSave()
    }

    /** Forget everything, then drop every cache built from what was learned. [done] runs on the main thread. */
    fun forgetEverything(context: android.content.Context, done: (Boolean) -> Unit) {
        resetJournalState()
        PlinthscapesLearning.clearAll(context) { ok ->
            onMemoryReplaced()
            done(ok)
        }
    }

    /** The memory was replaced (restore) or emptied: per-user caches start again. */
    fun onMemoryReplaced() {
        resetJournalState()
        TanglishPack.forgetPreferences()
        GlideTyping.invalidatePersonal()
    }

    private fun canJournal() = canLearn() && JournalPrivacy.mayRecord(Settings.getValues().mInputAttributes.mTargetApplicationPackageName)

    /**
     * Re-rank [results] with what the user has typed before, and add learned words the dictionaries did not offer.
     * Runs on every keypress, so it only does map look-ups and one pass over the learned words.
     */
    fun apply(results: SuggestionResults, composedData: ComposedData, ngramContext: NgramContext, locale: Locale?) {
        try {
            addExtras(results, composedData, ngramContext, locale)
        } catch (e: Exception) {
            helium314.keyboard.latin.utils.Log.w("MemorySuggestions", "extras failed", e)
        }
        if (!isActive()) return
        val memory = PlinthscapesLearning.memory
        val typed = composedData.mTypedWord
        val (prev1, prev2) = previousWords(ngramContext)
        val prev3 = thirdPreviousWord(ngramContext)
        if (!composedData.mIsBatchMode && (typed.isNotEmpty() || prev1 != null) && canJournal()) {
            // the dictionary's own offer before personal re-ranking (also next-word predictions): what the nightly tuning
            // replays; only kept where the journal may record, and only once Suggest confirms it was the strip query
            computed.set(Shown(typed, results.sortedByDescending { it.mScore }.take(8)
                .map { JournalCandidate(JournalPrivacy.mask(it.mWord), it.mScore.toDouble()) }, System.currentTimeMillis()))
        } else computed.set(null)
        val group = currentGroup()
        val now = PlinthscapesLearning.nowSeconds()

        val out = ArrayList<SuggestedWordInfo>(results.size + 4)
        val present = HashSet<String>()
        var reference = 0
        for (info in results) {
            if (info.mScore > reference && info.mWord != typed) reference = info.mScore
            present += PersonalMemory.keyOf(info.mWord)
            val m = memory.multiplier(info.mWord, typed, prev1, prev2, group, now, prev3)
            if (m == 0.0) continue // the user blocked this word
            out += if (m == 1.0) info else withScore(info, adjust(info.mScore, m))
        }

        if (!composedData.mIsBatchMode) {
            val prevContext = ngramContext.extractPrevWordsContext()
            val source = dictionaryFor(locale)
            if (typed.isNotEmpty()) {
                val base = if (reference > 0) reference else DEFAULT_COMPLETION_SCORE
                val typedKey = PersonalMemory.keyOf(typed)
                for (r in memory.completions(typed, prev1, prev2, group, now, 3, prev3)) {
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
                // two words typed without the space ("siteupdate"): offer "site update", never as an autocorrection
                if (typedKey !in present && typed.length >= 5) memory.splitMissingSpace(typed)?.let { split ->
                    val key = PersonalMemory.keyOf(split)
                    if (key !in present) {
                        present += key
                        out += SuggestedWordInfo(split, prevContext, (base * 0.95).toInt(), SuggestedWordInfo.KIND_COMPLETION, source,
                            SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
                    }
                }
            } else if (prev1 != null) {
                val base = if (reference > 0) reference else DEFAULT_PREDICTION_SCORE
                for (r in memory.nextWords(prev1, prev2, group, now, 3, prev3)) {
                    val key = PersonalMemory.keyOf(r.word)
                    if (key in present) continue
                    present += key
                    val factor = (0.6 + r.strength).coerceIn(0.6, 1.3)
                    out += SuggestedWordInfo(r.word, prevContext, (base * factor).toInt(), SuggestedWordInfo.KIND_PREDICTION,
                        source, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
                }
                // a two-word phrase the user very often types here, e.g. "site visit at" -> "Ayapakkam tomorrow"
                memory.phraseAfter(prev1, prev2, group, now)?.let { phrase ->
                    if (PersonalMemory.keyOf(phrase) !in present) {
                        present += PersonalMemory.keyOf(phrase)
                        out += SuggestedWordInfo(phrase, prevContext, (base * 0.95).toInt(), SuggestedWordInfo.KIND_PREDICTION,
                            source, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
                    }
                }
            }
        }
        results.clear()
        out.forEach { results.add(it) }
    }

    /**
     * Construction word pack completions (never above the best suggestion unless typed in full).
     */
    private fun addExtras(results: SuggestionResults, composedData: ComposedData, ngramContext: NgramContext, locale: Locale?) {
        if (composedData.mIsBatchMode) return
        val typed = composedData.mTypedWord
        if (typed.length < 2) return
        val prevContext = ngramContext.extractPrevWordsContext()
        val source = dictionaryFor(locale)
        val present = results.mapTo(HashSet()) { PersonalMemory.keyOf(it.mWord) }
        val best = results.maxOfOrNull { it.mScore } ?: 0
        val base = if (best > 0) best else DEFAULT_COMPLETION_SCORE
        // construction words
        val typedKey = PersonalMemory.keyOf(typed)
        for (w in WordPack.completions(typed, 2)) {
            val key = PersonalMemory.keyOf(w)
            if (key in present) continue
            present += key
            val exact = key == typedKey
            val kind = if (exact) SuggestedWordInfo.KIND_CORRECTION or SuggestedWordInfo.KIND_FLAG_EXACT_MATCH else SuggestedWordInfo.KIND_COMPLETION
            results.add(SuggestedWordInfo(w, prevContext, if (exact) base + 1 else (base * 0.9).toInt(), kind, source,
                SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE))
        }
        // Tanglish words: a typed Tanglish word is kept as typed (never "corrected" into English),
        // and one completion is offered below the dictionary's best
        if (!Settings.getValues().mPlinthscapesTanglish) return
        if (typedKey !in present && TanglishPack.contains(typedKey)) {
            present += typedKey
            results.add(SuggestedWordInfo(typed, prevContext, base + 1, SuggestedWordInfo.KIND_CORRECTION or SuggestedWordInfo.KIND_FLAG_EXACT_MATCH,
                source, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE))
        }
        for (w in TanglishPack.completions(typed, 1)) {
            val key = PersonalMemory.keyOf(w)
            if (key in present) continue
            present += key
            results.add(SuggestedWordInfo(w, prevContext, (base * 0.75).toInt(), SuggestedWordInfo.KIND_COMPLETION, source,
                SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE))
        }
    }

    private fun adjust(score: Int, m: Double): Int {
        val v = PersonalMemory.adjustScore(score.toDouble(), m)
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
        var prev3 = thirdPreviousWord(ngramContext)
        var startOfSentence = wasAutoCapitalized || ngramContext.isBeginningOfSentenceContext
        val journal = canJournal()
        // a tapped two-word phrase arrives as two words: both were picked, not typed
        val phrasePicked = words.size > 1 && pickedWord?.let { p -> System.currentTimeMillis() - pickedMillis < 10_000 &&
            PersonalMemory.keyOf(p) == PersonalMemory.keyOf(words.joinToString(" ")) } == true
        // learning and its journal event go together, so a memory save never falls between them
        synchronized(PlinthscapesLearning.memory) {
            for (w in words) {
                PlinthscapesLearning.memory.learnWord(w, prev1, prev2, group, startOfSentence, now, prev3)
                if (phrasePicked) PlinthscapesLearning.memory.onPicked(w, now)
                TanglishPack.noteUserWord(w)
                if (journal) recordCommit(w, listOfNotNull(prev1, prev2, prev3), group, startOfSentence, now, words.size == 1, phrasePicked)
                prev3 = prev2; prev2 = prev1; prev1 = w; startOfSentence = false
            }
        }
        // the personal tap model learns from a word kept exactly as it was tapped (it checks the letters itself)
        if (journal && words.size == 1 && !phrasePicked && Settings.getValues().mPlinthscapesTapModel)
            PlinthscapesLearning.taps.confirmWord(words[0], now)
        else helium314.keyboard.keyboard.PersonalTaps.reset()
        if (phrasePicked) pickedWord = null
        PlinthscapesLearning.scheduleSave()
    }

    /** Works out how the word was entered (typed, picked, autocorrected, swiped) and journals it. */
    private fun recordCommit(word: String, context: List<String>, group: AppGroup, startOfSentence: Boolean, now: Long, single: Boolean,
                             phrasePicked: Boolean = false) {
        if (PersonalMemory.cleanWord(word) == null) return
        val millis = System.currentTimeMillis()
        val key = PersonalMemory.keyOf(word)
        val picked = single && pickedWord != null && PersonalMemory.keyOf(pickedWord!!) == key && millis - pickedMillis < 10_000
        val swipe = lastSwipe?.takeIf { single && !it.used && millis - it.millis < 20_000 }
        // a next-word prediction (nothing typed) only counts if it was tapped
        val shown = lastShown?.takeIf { single && millis - it.millis < 20_000 && (it.typed.isNotEmpty() || picked) }
        if (single) pickedWord = null
        val event = when {
            phrasePicked -> JournalEvent(now, JournalEvent.COMMIT, group.ordinal, context.map(JournalPrivacy::mask), JournalPrivacy.mask(word), "",
                JournalEvent.METHOD_PICKED, startOfSentence)
            swipe != null -> {
                swipe.used = true
                JournalEvent(now, JournalEvent.COMMIT, group.ordinal, context.map(JournalPrivacy::mask), JournalPrivacy.mask(word), "",
                    JournalEvent.METHOD_SWIPED, startOfSentence, swipe.candidates.indexOfFirst { PersonalMemory.keyOf(it.word) == key }, swipe.candidates)
            }
            shown != null -> {
                val method = when {
                    picked -> JournalEvent.METHOD_PICKED
                    PersonalMemory.keyOf(shown.typed) == key -> JournalEvent.METHOD_TYPED
                    else -> JournalEvent.METHOD_AUTOCORRECTED
                }
                JournalEvent(now, JournalEvent.COMMIT, group.ordinal, context.map(JournalPrivacy::mask), JournalPrivacy.mask(word),
                    JournalPrivacy.mask(shown.typed), method, startOfSentence,
                    shown.candidates.indexOfFirst { PersonalMemory.keyOf(it.word) == key }, shown.candidates)
            }
            else -> JournalEvent(now, JournalEvent.COMMIT, group.ordinal, context.map(JournalPrivacy::mask), JournalPrivacy.mask(word),
                if (picked) "" else JournalPrivacy.mask(word), if (picked) JournalEvent.METHOD_PICKED else JournalEvent.METHOD_TYPED, startOfSentence)
        }
        lastShown = null
        PlinthscapesLearning.record(event)
    }

    fun onSuggestionPicked(word: String) {
        if (!canLearn() || word.isEmpty()) return
        if (word.contains(' ')) return // a phrase: its words were counted as picked when committed
        PlinthscapesLearning.memory.onPicked(word, PlinthscapesLearning.nowSeconds())
        PlinthscapesLearning.scheduleSave()
    }

    fun onCorrectionUndone(typed: String, corrected: String) {
        if (!canLearn()) return
        synchronized(PlinthscapesLearning.memory) {
            PlinthscapesLearning.memory.onCorrectionUndone(typed, corrected, PlinthscapesLearning.nowSeconds())
            if (canJournal()) PlinthscapesLearning.record(JournalEvent(PlinthscapesLearning.nowSeconds(), JournalEvent.UNDO,
                currentGroup().ordinal, emptyList(), JournalPrivacy.mask(corrected), JournalPrivacy.mask(typed)))
        }
        PlinthscapesLearning.scheduleSave()
    }

    fun onWordDeleted(word: String) {
        if (!canLearn()) return
        synchronized(PlinthscapesLearning.memory) {
            PlinthscapesLearning.memory.onWordDeleted(word, PlinthscapesLearning.nowSeconds())
            if (canJournal()) PlinthscapesLearning.record(JournalEvent(PlinthscapesLearning.nowSeconds(), JournalEvent.DELETE,
                currentGroup().ordinal, emptyList(), JournalPrivacy.mask(word), ""))
        }
        PlinthscapesLearning.scheduleSave()
    }
}
