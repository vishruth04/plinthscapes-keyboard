// SPDX-License-Identifier: GPL-3.0-only
package com.plinthscapes.keyboard.learning

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

/** 0.8: personal tap model, typing stats, clipboard guard, missing-space split. */
class Version08Test {
    private val t0 = 1_800_000_000L
    // a 1000 px wide keyboard, rows 100 px high, keys 100 x 90 px
    private val layout = TapModel.Layout(width = 1000, top = 0, rowHeight = 100, keyWidth = 100, keyHeight = 90)
    private val board = "1000x400"

    /** Taps each letter of [word] [offX] px right of its key centre (key centres faked at x=200, y=150: row 1, left half). */
    private fun TapModel.typeWord(word: String, offX: Int, offY: Int = 0) {
        word.forEach { c -> noteLetterTap(board, c.code, 200 + offX, 150 + offY, 200, 150, layout) }
        noteOtherKey()
    }

    // ------------------------------------------------------------------ tap model

    @Test fun `taps only teach when the word is kept exactly as tapped`() {
        val m = TapModel()
        m.typeWord("site", 20)
        assertFalse(m.confirmWord("sitr", t0))      // autocorrected or picked: different letters
        assertEquals(0L, m.tapsLearned())
        m.typeWord("site", 20)
        assertTrue(m.confirmWord("Site", t0))       // capitals don't matter
        assertEquals(4L, m.tapsLearned())
    }

    @Test fun `backspace removes the last tap, and a single letter never teaches`() {
        val m = TapModel()
        "sitx".forEach { m.noteLetterTap(board, it.code, 220, 150, 200, 150, layout) }
        m.noteDelete()
        m.noteLetterTap(board, 'e'.code, 220, 150, 200, 150, layout)
        m.noteOtherKey()
        assertTrue(m.confirmWord("site", t0))
        m.typeWord("a", 20)
        assertFalse(m.confirmWord("a", t0))
    }

    @Test fun `no shift until enough taps, then it moves the tap back by the learned offset, capped`() {
        val m = TapModel()
        assertNull(m.shift(board, 200, 150, layout).takeIf { it != Pair(0, 0) })
        // the user always hits 20 px (0.2 key) to the right of the centre
        repeat(60) { m.typeWord("site", 20); m.confirmWord("site", t0) }   // 240 taps
        val (dx, dy) = m.shift(board, 200, 150, layout)
        assertEquals(-20, dx)
        assertEquals(0, dy)
        // other areas (right half, other rows) are untouched
        assertEquals(Pair(0, 0), m.shift(board, 800, 150, layout))
        assertEquals(Pair(0, 0), m.shift(board, 200, 50, layout))
        // another screen size has its own model
        assertEquals(Pair(0, 0), m.shift("600x300", 200, 150, layout))
        // a huge offset is capped at a quarter key
        val big = TapModel()
        repeat(100) { big.typeWord("site", 49); big.confirmWord("site", t0) }
        assertEquals(-25, big.shift(board, 200, 150, layout).first)
    }

    @Test fun `half-learned areas get part of the shift`() {
        val m = TapModel()
        repeat(15) { m.typeWord("site", 20); m.confirmWord("site", t0) }   // 60 taps: weight (60-30)/120 = 0.25
        assertEquals(-5, m.shift(board, 200, 150, layout).first)
    }

    @Test fun `tap model saves, loads, clears, ignores damaged lines and is never stores letters`() {
        val m = TapModel()
        repeat(60) { m.typeWord("site", 20, -9); m.confirmWord("site", t0) }
        val text = m.encode()
        assertFalse(text.contains("site"))
        val back = TapModel()
        back.decode(text + "\nbroken|line\nx|1|1,2")
        assertEquals(m.shift(board, 200, 150, layout), back.shift(board, 200, 150, layout))
        assertEquals(1, back.boardCount())
        back.clear()
        assertEquals(0L, back.tapsLearned())
    }

    @Test fun `switched off model neither learns nor shifts`() {
        val m = TapModel()
        repeat(60) { m.typeWord("site", 20); m.confirmWord("site", t0) }
        m.enabled = false
        assertEquals(Pair(0, 0), m.shift(board, 200, 150, layout))
        m.typeWord("site", 20)
        assertFalse(m.confirmWord("site", t0))
    }

    @Test fun `only the 8 most recently used screen sizes are kept`() {
        val m = TapModel()
        for (i in 0 until 10) {
            "ab".forEach { m.noteLetterTap("b$i", it.code, 200, 150, 200, 150, layout) }
            m.noteOtherKey()
            m.confirmWord("ab", t0 + i)
        }
        assertEquals(8, m.boardCount())
    }

    // ------------------------------------------------------------------ stats

    private fun PersonalMemory.type(sentence: String, now: Long = t0, group: AppGroup = AppGroup.CHAT) {
        var p1: String? = null
        var p2: String? = null
        sentence.split(" ").forEachIndexed { i, w -> learnWord(w, p1, p2, group, i == 0, now); p2 = p1; p1 = w }
    }

    @Test fun `most used words, per app, lately, phrases and totals`() {
        val m = PersonalMemory()
        repeat(5) { m.type("site visit tomorrow") }
        repeat(2) { m.type("cement order", group = AppGroup.WORK) }
        repeat(3) { m.type("please call", now = t0 + 200L * 24 * 3600) } // much later: "lately" favours these
        val now = t0 + 200L * 24 * 3600
        val top = m.wordStats(now, 10, PersonalMemory.StatOrder.ALL_TIME)
        assertEquals("site", top[0].word.lowercase())
        assertEquals(5, top[0].count)
        val lately = m.wordStats(now, 10, PersonalMemory.StatOrder.LATELY)
        assertEquals(setOf("please", "call"), lately.take(2).map { it.word.lowercase() }.toSet())
        val work = m.wordStats(now, 10, PersonalMemory.StatOrder.ALL_TIME, AppGroup.WORK)
        assertEquals(setOf("cement", "order"), work.map { it.word.lowercase() }.toSet())
        val search = m.wordStats(now, 10, PersonalMemory.StatOrder.ALL_TIME, startsWith = "Ce")
        assertEquals(listOf("cement"), search.map { it.word.lowercase() })
        val phrases = m.topPhrases(t0, 5)
        assertTrue(phrases.any { it.phrase.lowercase() == "site visit" })
        assertTrue(m.topPhrases(t0, 5, words3 = true).any { it.phrase.lowercase() == "site visit tomorrow" })
        val s = m.summary()
        assertEquals(15 + 4 + 6L, s.wordsTyped)
        assertEquals(7, s.learnedWords)
        assertEquals(4L, s.perGroup[AppGroup.WORK.ordinal])
        // a blocked word drops out of the lists
        m.setBlocked("site", true)
        assertFalse(m.wordStats(now, 10, PersonalMemory.StatOrder.ALL_TIME).any { it.word.lowercase() == "site" })
        assertFalse(m.topPhrases(t0, 5).any { it.phrase.lowercase().contains("site") })
    }

    @Test fun `words per day are counted, saved, merged from the journal without double counting`() {
        val zone = ZoneOffset.UTC
        val st = TypingStats(zone)
        val day1 = LocalDate.of(2026, 12, 16).atStartOfDay(zone).toEpochSecond() + 3600
        val day2 = day1 + 24 * 3600
        fun commit(sec: Long) = JournalEvent(sec, JournalEvent.COMMIT, 0, emptyList(), "word", "word", JournalEvent.METHOD_TYPED, false)
        repeat(3) { st.record(commit(day1)) }
        repeat(2) { st.record(commit(day2)) }
        val back = TypingStats(zone).apply { decode(st.encode()) }
        assertTrue(back.hasDays())
        assertEquals(listOf(3L, 2L), back.lastDays(2, LocalDate.of(2026, 12, 17)).map { it.second })
        assertEquals(1, back.latest(5).size) // weeks still load next to the days
        // the journal says day1 had 5 (some before the counting started): the larger number wins, nothing is added twice
        val counts = HashMap<LocalDate, Long>()
        back.countDays(List(5) { commit(day1) }, counts)
        back.mergeDays(counts)
        assertEquals(listOf(5L, 2L), back.lastDays(2, LocalDate.of(2026, 12, 17)).map { it.second })
        // an old stats file (weeks only) still loads
        val old = TypingStats(zone).apply { decode(st.latest(1).first().encode()) }
        assertFalse(old.hasDays())
        assertEquals(1, old.latest(5).size)
    }

    // ------------------------------------------------------------------ clipboard guard

    @Test fun `OTPs, PINs, cards, accounts and private clips stay out of the history`() {
        assertTrue(ClipGuard.keepOutOfHistory("482913", false))
        assertTrue(ClipGuard.keepOutOfHistory(" 4829 ", false))
        assertTrue(ClipGuard.keepOutOfHistory("482913 is your OTP for login. Do not share it with anyone.", false))
        assertTrue(ClipGuard.keepOutOfHistory("Your verification code: 55120", false))
        assertTrue(ClipGuard.keepOutOfHistory("4111 1111 1111 1111", false))
        assertTrue(ClipGuard.keepOutOfHistory("card 4111-1111-1111-1111 exp 12/29", false))
        assertTrue(ClipGuard.keepOutOfHistory("1234 5678 9012", false))        // Aadhaar-like
        assertTrue(ClipGuard.keepOutOfHistory("50100123456789", false))        // bank account
        assertTrue(ClipGuard.keepOutOfHistory("anything at all", true))       // marked private by the app
        // useful things stay
        assertFalse(ClipGuard.keepOutOfHistory("9876543210", false))           // phone
        assertFalse(ClipGuard.keepOutOfHistory("+91 98765 43210", false))
        assertFalse(ClipGuard.keepOutOfHistory("Site visit at 10:30, bring 2400 sqft drawings", false))
        assertFalse(ClipGuard.keepOutOfHistory("Rs. 1,59,30,000", false))
        assertFalse(ClipGuard.keepOutOfHistory("123", false))
        assertFalse(ClipGuard.luhn("4111111111111112"))
    }

    // ------------------------------------------------------------------ missing space

    @Test fun `two words typed together are split into words the user knows`() {
        val m = PersonalMemory()
        repeat(3) { m.type("site update") }
        repeat(3) { m.type("Ayapakkam visit") }
        assertEquals("site update", m.splitMissingSpace("siteupdate"))
        assertEquals("Site update", m.splitMissingSpace("Siteupdate"))
        assertEquals("Ayapakkam visit", m.splitMissingSpace("ayapakkamvisit"))
        assertNull(m.splitMissingSpace("siteupdat"))        // second half not a known word
        assertNull(m.splitMissingSpace("site"))             // too short
        repeat(2) { m.type("siteupdate") }
        assertNull(m.splitMissingSpace("siteupdate"))      // the user really types it as one word
        assertNotNull(m.splitMissingSpace("updatesite"))
    }
}
