/*
 * Plinthscapes Keyboard - connects the personal tap model (com.plinthscapes.keyboard.learning.TapModel) to key detection.
 * SPDX-License-Identifier: GPL-3.0-only
 */
package helium314.keyboard.keyboard

import com.plinthscapes.keyboard.learning.PlinthscapesLearning
import com.plinthscapes.keyboard.learning.TapModel
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.keyboard.internal.keyboard_parser.floris.KeyCode
import java.util.WeakHashMap

object PersonalTaps {
    const val PREF_TAP_MODEL = "plinthscapes_tap_model"
    const val DEFAULT_TAP_MODEL = true

    private class Info(val board: String, val layout: TapModel.Layout)
    private val infos = WeakHashMap<Keyboard, Info>()

    private fun model(): TapModel? =
        if (PlinthscapesLearning.isReady && Settings.getValues().mPlinthscapesTapModel) PlinthscapesLearning.taps else null

    private fun info(k: Keyboard): Info? {
        if (!k.mId.element.isAlphabet) return null
        synchronized(infos) {
            return infos.getOrPut(k) {
                Info(TapModel.boardName(k.mOccupiedWidth, k.mOccupiedHeight, k.mId.isSplitLayout, k.mId.oneHandedModeEnabled),
                    TapModel.Layout(k.mOccupiedWidth, k.mTopPadding, k.mMostCommonKeyHeight + k.mVerticalGap,
                        k.mMostCommonKeyWidth.coerceAtLeast(1), k.mMostCommonKeyHeight.coerceAtLeast(1)))
            }
        }
    }

    /** The learned shift for a tap at (x, y) in keyboard coordinates, as {dx, dy}; null when there is none. */
    @JvmStatic
    fun shift(k: Keyboard?, x: Int, y: Int): IntArray? {
        if (k == null) return null
        val m = model() ?: return null
        val i = info(k) ?: return null
        val (dx, dy) = m.shift(i.board, x, y, i.layout)
        return if (dx == 0 && dy == 0) null else intArrayOf(dx, dy)
    }

    /** Called for every key the user taps (not for repeats or popups). x, y are the raw tap in keyboard coordinates. */
    @JvmStatic
    fun onKeyTapped(k: Keyboard?, key: Key, code: Int, x: Int, y: Int) {
        val m = model() ?: return
        val i = k?.let { info(it) }
        when {
            code == KeyCode.DELETE -> m.noteDelete()
            i != null && code > 0 && Character.isLetter(code) && x >= 0 && y >= 0 ->
                m.noteLetterTap(i.board, code, x, y, key.x + key.width / 2, key.y + key.height / 2, i.layout)
            else -> m.noteOtherKey()
        }
    }

    @JvmStatic
    fun reset() { if (PlinthscapesLearning.isReady) PlinthscapesLearning.taps.reset() }
}
