/*
 * Plinthscapes Keyboard - personal tap model: learns where the user's thumbs really land on the letter keys.
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * Same idea as Gboard's "spatial model personalization" (Google research, arXiv 2209.11311): keep a small average
 * offset per area of the keyboard and read taps with it. The keyboard is split into 8 areas (4 rows x left/right half),
 * learned separately for each keyboard size, so the Fold's outer and inner screens (and landscape) each get their own.
 *
 * Privacy: only the averaged offsets are kept (16 numbers per keyboard size); no letters, words or tap positions are
 * stored. A tap only teaches the model once the word it belongs to was kept exactly as tapped (no autocorrection,
 * no pick), and never in password fields, incognito mode or never-learn apps (the caller checks that).
 *
 * Pure Kotlin (no Android classes), so it is unit tested on the laptop.
 */
package com.plinthscapes.keyboard.learning

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class TapModel {
    /** Average offset of the user's taps from the key centre, as a fraction of the key width/height. */
    class Area(var dx: Double = 0.0, var dy: Double = 0.0, var n: Int = 0)

    /** One keyboard size (e.g. the Fold's inner screen in portrait). */
    class Board(val areas: Array<Area> = Array(AREAS) { Area() }, var lastUsedSeconds: Long = 0)

    /** A letter tap waiting for its word to be confirmed. Offsets are from the raw tap, before any correction. */
    class Tap(val letter: Int, val area: Int, val offX: Double, val offY: Double)

    private val boards = LinkedHashMap<String, Board>()
    private val pending = ArrayList<Tap>()
    private var pendingBoard: String? = null
    private var wordClosed = false

    @Volatile var enabled = true
    @Volatile var changeCount = 0L
        private set

    // ------------------------------------------------------------------ reading taps

    /**
     * The shift (in pixels) to add to a raw tap at ([x], [y]) before finding the key: minus the learned average offset
     * of that area, scaled in as the area gathers taps, and capped so a key can never move more than a quarter of its width.
     */
    @Synchronized
    fun shift(board: String, x: Int, y: Int, layout: Layout): Pair<Int, Int> {
        if (!enabled) return ZERO
        val b = boards[board] ?: return ZERO
        val a = b.areas[layout.areaOf(x, y)]
        val w = weight(a.n)
        if (w <= 0.0) return ZERO
        return Pair((-a.dx * w * layout.keyWidth).toInt(), (-a.dy * w * layout.keyHeight).toInt())
    }

    /** Remember a letter tap (raw position) on the key with centre ([keyCenterX], [keyCenterY]). */
    @Synchronized
    fun noteLetterTap(board: String, letter: Int, x: Int, y: Int, keyCenterX: Int, keyCenterY: Int, layout: Layout) {
        if (!enabled) return
        if (wordClosed || pendingBoard != board) { pending.clear(); wordClosed = false; pendingBoard = board }
        if (pending.size >= MAX_WORD) return
        val offX = ((x - keyCenterX).toDouble() / layout.keyWidth).coerceIn(-0.5, 0.5)
        val offY = ((y - keyCenterY).toDouble() / layout.keyHeight).coerceIn(-0.5, 0.5)
        pending += Tap(Character.toLowerCase(letter), layout.areaOf(x, y), offX, offY)
    }

    /** Backspace: the last letter is gone (after a space, start over: we can no longer tell which taps are left). */
    @Synchronized
    fun noteDelete() {
        if (wordClosed) { pending.clear(); wordClosed = false } else if (pending.isNotEmpty()) pending.removeAt(pending.size - 1)
    }

    /** Space, punctuation or any other key: the word is finished; its taps wait for [confirmWord]. */
    @Synchronized
    fun noteOtherKey() { wordClosed = true }

    /** Cursor moved, new text field, swipe, paste...: the taps no longer belong to one known word. */
    @Synchronized
    fun reset() { pending.clear(); wordClosed = false }

    /**
     * A word was committed. If it is exactly the letters that were tapped (kept as typed), every tap was meant for the
     * key it landed on, so the taps teach the model. Returns true if it learned.
     */
    @Synchronized
    fun confirmWord(word: String, nowSeconds: Long): Boolean {
        val board = pendingBoard
        val taps = ArrayList(pending)
        pending.clear(); wordClosed = false
        if (!enabled || board == null || taps.size < MIN_WORD) return false
        val letters = word.codePoints().toArray()
        if (letters.size != taps.size) return false
        for (i in letters.indices) if (Character.toLowerCase(letters[i]) != taps[i].letter) return false
        val b = boards.getOrPut(board) { Board() }
        b.lastUsedSeconds = nowSeconds
        for (t in taps) learn(b.areas[t.area], t.offX, t.offY)
        while (boards.size > MAX_BOARDS) boards.remove(boards.minByOrNull { it.value.lastUsedSeconds }!!.key)
        changeCount++
        return true
    }

    private fun learn(a: Area, offX: Double, offY: Double) {
        // running average for the first taps, then a slow moving average so the model follows changes in grip
        val rate = max(1.0 / (a.n + 1), SLOW_RATE)
        a.dx = (a.dx + rate * (offX - a.dx)).coerceIn(-MAX_X, MAX_X)
        a.dy = (a.dy + rate * (offY - a.dy)).coerceIn(-MAX_Y, MAX_Y)
        if (a.n < Int.MAX_VALUE) a.n++
    }

    // ------------------------------------------------------------------ inspecting, clearing, saving

    @Synchronized
    fun boardCount() = boards.size

    @Synchronized
    fun tapsLearned(): Long = boards.values.sumOf { b -> b.areas.sumOf { it.n.toLong() } }

    /** The biggest learned shift on any board, as a fraction of a key (for the settings summary). */
    @Synchronized
    fun largestShift(): Double = boards.values.maxOfOrNull { b ->
        b.areas.maxOf { a -> weight(a.n) * max(abs(a.dx), abs(a.dy)) }
    } ?: 0.0

    @Synchronized
    fun clear() { boards.clear(); pending.clear(); wordClosed = false; changeCount++ }

    /** Text form: one line per board, "name|lastUsed|dx,dy,n;dx,dy,n;..." */
    @Synchronized
    fun encode(): String = boards.entries.joinToString("\n") { (name, b) ->
        name.replace('|', '_').replace('\n', '_') + "|" + b.lastUsedSeconds + "|" +
            b.areas.joinToString(";") { "${round4(it.dx)},${round4(it.dy)},${it.n}" }
    }

    @Synchronized
    fun decode(text: String?) {
        boards.clear()
        text?.lines()?.forEach { line ->
            try {
                val parts = line.split('|')
                if (parts.size != 3) return@forEach
                val areas = parts[2].split(';').map { a ->
                    val v = a.split(',')
                    Area(v[0].toDouble().coerceIn(-MAX_X, MAX_X), v[1].toDouble().coerceIn(-MAX_Y, MAX_Y), max(0, v[2].toInt()))
                }
                if (areas.size == AREAS) boards[parts[0]] = Board(areas.toTypedArray(), parts[1].toLong())
            } catch (e: Exception) { /* skip a damaged line */ }
        }
    }

    /** Where the letter rows are, to tell which area a tap is in. */
    class Layout(val width: Int, val top: Int, val rowHeight: Int, val keyWidth: Int, val keyHeight: Int) {
        fun areaOf(x: Int, y: Int): Int {
            val row = if (rowHeight <= 0) 0 else min(ROWS - 1, max(0, (y - top) / rowHeight))
            val half = if (x < width / 2) 0 else 1
            return row * 2 + half
        }
    }

    companion object {
        const val ROWS = 4
        const val AREAS = ROWS * 2
        /** No shift until an area has this many confirmed taps; full shift once it has [FULL_AT]. */
        const val START_AT = 30
        const val FULL_AT = 150
        const val MAX_X = 0.25
        const val MAX_Y = 0.2
        const val SLOW_RATE = 0.01
        const val MIN_WORD = 2
        const val MAX_WORD = 32
        const val MAX_BOARDS = 8
        private val ZERO = Pair(0, 0)

        fun weight(n: Int): Double = ((n - START_AT).toDouble() / (FULL_AT - START_AT)).coerceIn(0.0, 1.0)

        fun boardName(width: Int, height: Int, split: Boolean, oneHanded: Boolean): String =
            "${width}x$height" + (if (split) "s" else "") + (if (oneHanded) "o" else "")

        private fun round4(d: Double) = Math.round(d * 10000) / 10000.0
    }
}
