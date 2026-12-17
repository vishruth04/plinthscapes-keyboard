/*
 * Plinthscapes Keyboard - shows smart chips (calculator, lakh/crore words, unit and date answers) in the strip.
 * SPDX-License-Identifier: GPL-3.0-only
 */
package helium314.keyboard.latin

import com.plinthscapes.keyboard.chips.Chip
import com.plinthscapes.keyboard.chips.SmartChips
import helium314.keyboard.latin.SuggestedWords.SuggestedWordInfo
import helium314.keyboard.latin.common.ComposedData
import helium314.keyboard.latin.dictionary.Dictionary
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.settings.SettingsValuesForSuggestion

object SmartChipSuggestions {
    const val TYPE_SMART_CHIP = "plinthscapes_smart_chip"
    const val PREF_SMART_CHIPS = "plinthscapes_smart_chips"
    const val PREF_SNIPPETS = "plinthscapes_snippets"

    private object ChipSource : Dictionary(TYPE_SMART_CHIP, null) {
        override fun getSuggestions(
            composedData: ComposedData, ngramContext: NgramContext, proximityInfoHandle: Long,
            settingsValuesForSuggestion: SettingsValuesForSuggestion, sessionId: Int, weightForLocale: Float,
            inOutWeightOfLangModelVsSpatialModel: FloatArray
        ): ArrayList<SuggestedWordInfo>? = null
        override fun isInDictionary(word: String) = false
    }

    @Volatile private var lastChips: Map<String, Chip> = emptyMap()

    /** Whether typing [codePoint] can start a chip, so the strip should be refreshed. */
    @JvmStatic fun isTrigger(codePoint: Int) = codePoint == '='.code &&
            (Settings.getValues().mSmartChipsEnabled || Settings.getValues().mPlinthscapesSnippets.isNotEmpty())

    /** Chips for the text before the cursor as strip suggestions, or null when there are none. */
    @JvmStatic fun suggestions(textBeforeCursor: CharSequence?, sequenceNumber: Int): SuggestedWords? {
        val sv = Settings.getValues()
        val chips = if (sv.mSmartChipsEnabled) SmartChips.compute(textBeforeCursor, snippets = sv.mPlinthscapesSnippets)
            else SmartChips.compute(textBeforeCursor, snippets = sv.mPlinthscapesSnippets).filter { c -> sv.mPlinthscapesSnippets.containsValue(c.text) }
        if (chips.isEmpty()) return null
        lastChips = chips.associateBy { it.text }
        val infos = ArrayList<SuggestedWordInfo>(chips.size)
        // shown like next-word predictions: no typed word in the list
        val typed = SuggestedWordInfo("", "", SuggestedWordInfo.MAX_SCORE, SuggestedWordInfo.KIND_TYPED,
            Dictionary.DICTIONARY_USER_TYPED, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
        chips.forEachIndexed { i, c ->
            infos += SuggestedWordInfo(c.text, "", SuggestedWordInfo.MAX_SCORE - i, SuggestedWordInfo.KIND_COMPLETION,
                ChipSource, SuggestedWordInfo.NOT_AN_INDEX, SuggestedWordInfo.NOT_A_CONFIDENCE)
        }
        return SuggestedWords(infos, null, typed, false, false, false, SuggestedWords.INPUT_STYLE_PREDICTION, sequenceNumber)
    }

    /**
     * The same chip again from the text before the cursor right now, or null if that text no longer gives it
     * (so a stale chip never deletes text it did not come from).
     */
    @JvmStatic fun revalidate(chip: Chip, textBeforeCursor: CharSequence?): Chip? {
        val sv = Settings.getValues()
        return SmartChips.compute(textBeforeCursor, snippets = sv.mPlinthscapesSnippets).firstOrNull { it == chip }
    }

    /** The chip behind a picked suggestion, or null if it is an ordinary word. */
    @JvmStatic fun chipFor(info: SuggestedWordInfo): Chip? =
        if (info.mSourceDict?.mDictType == TYPE_SMART_CHIP) lastChips[info.mWord] else null
}
