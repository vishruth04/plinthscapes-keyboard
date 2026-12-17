// SPDX-License-Identifier: GPL-3.0-only
package com.plinthscapes.keyboard.learning

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

class PersonalMemoryTest {
    private val day = 24L * 3600
    private val t0 = 1_800_000_000L

    private fun PersonalMemory.type(sentence: String, now: Long = t0, group: AppGroup = AppGroup.CHAT) {
        var p1: String? = null
        var p2: String? = null
        sentence.split(" ").forEachIndexed { i, w ->
            learnWord(w, p1, p2, group, i == 0, now)
            p2 = p1; p1 = w
        }
    }

    @Test fun `a word used once is not suggested, twice it is`() {
        val m = PersonalMemory()
        m.type("plinthscapes")
        assertFalse(m.isKnown("plinthscapes"))
        assertTrue(m.completions("plin", null, null, AppGroup.CHAT, t0, 3).isEmpty())
        m.type("plinthscapes")
        assertTrue(m.isKnown("Plinthscapes"))
        assertEquals("plinthscapes", m.completions("plin", null, null, AppGroup.CHAT, t0, 3).first().word)
    }

    @Test fun `names typed with a capital in mid-sentence keep the capital`() {
        val m = PersonalMemory()
        m.type("call Arun today")
        m.type("ask Arun about cement")
        assertEquals("Arun", m.displayOf("arun"))
        // capital at the start of a sentence tells us nothing
        m.type("Cement price")
        assertEquals("cement", m.displayOf("cement"))
    }

    @Test fun `learns what comes next`() {
        val m = PersonalMemory()
        repeat(3) { m.type("site visit tomorrow") }
        m.type("site offise") // a one-off typo is never predicted
        repeat(2) { m.type("site office") }
        val next = m.nextWords("site", null, AppGroup.CHAT, t0, 3).map { it.word }
        assertTrue("offise" !in next)
        assertEquals("visit", next.first())
        assertTrue("office" in next)
        val afterTwo = m.nextWords("visit", "site", AppGroup.CHAT, t0, 3).map { it.word }
        assertEquals(listOf("tomorrow"), afterTwo)
    }

    @Test fun `context raises the right word`() {
        val m = PersonalMemory()
        repeat(4) { m.type("anna call pannunga") }
        val inContext = m.multiplier("pannunga", "", "call", "anna", AppGroup.CHAT, t0)
        val noContext = m.multiplier("pannunga", "", "hello", null, AppGroup.CHAT, t0)
        assertTrue(inContext > noContext)
        assertTrue(noContext > 1.0)
        assertEquals(1.0, m.multiplier("unknownword", "", null, null, AppGroup.CHAT, t0), 0.0)
    }

    @Test fun `old habits fade`() {
        val m = PersonalMemory()
        repeat(5) { m.type("ayapakkam") }
        val fresh = m.multiplier("ayapakkam", "", null, null, AppGroup.CHAT, t0)
        val later = m.multiplier("ayapakkam", "", null, null, AppGroup.CHAT, t0 + 180 * day)
        assertTrue(fresh > later)
        assertTrue(later >= 1.0)
    }

    @Test fun `undoing an autocorrection teaches both ways`() {
        val m = PersonalMemory()
        m.type("seri")
        m.onCorrectionUndone(typed = "seri", corrected = "series", nowSeconds = t0 + 10)
        assertTrue("typed word is known straight away", m.isKnown("seri"))
        val whenTypingSeri = m.multiplier("series", "seri", null, null, AppGroup.CHAT, t0 + 20)
        val otherwise = m.multiplier("series", "seri", null, null, AppGroup.CHAT, t0 + 20 + 400 * day)
        assertTrue(whenTypingSeri < 0.3)
        assertTrue(otherwise > whenTypingSeri)
    }

    @Test fun `picked suggestions rank higher`() {
        val m = PersonalMemory()
        m.type("quotation"); m.type("quotation")
        val before = m.multiplier("quotation", "quo", null, null, AppGroup.EMAIL, t0)
        m.onPicked("quotation", t0)
        assertTrue(m.multiplier("quotation", "quo", null, null, AppGroup.EMAIL, t0) > before)
    }

    @Test fun `deleting a word right away undoes the learning`() {
        val m = PersonalMemory()
        m.type("tpyo")
        m.type("tpyo", now = t0 + 5)
        m.onWordDeleted("tpyo", t0 + 10)
        assertFalse(m.isKnown("tpyo"))
    }

    @Test fun `blocked words are never suggested`() {
        val m = PersonalMemory()
        repeat(3) { m.type("badword") }
        m.setBlocked("badword", true)
        assertTrue(m.completions("bad", null, null, AppGroup.CHAT, t0, 3).isEmpty())
        assertEquals(0.0, m.multiplier("badword", "", null, null, AppGroup.CHAT, t0), 0.0)
    }

    @Test fun `numbers, links, emails and single letters are not learned`() {
        assertNull(PersonalMemory.cleanWord("9940264116"))
        assertNull(PersonalMemory.cleanWord("https://x.com/a"))
        assertNull(PersonalMemory.cleanWord("a@b.com"))
        assertNull(PersonalMemory.cleanWord("a"))
        assertNull(PersonalMemory.cleanWord("12345ab"))
        assertEquals("don't", PersonalMemory.cleanWord("don't"))
        assertEquals("வணக்கம்", PersonalMemory.cleanWord("வணக்கம்"))
        assertEquals("GST", PersonalMemory.cleanWord("GST,"))
    }

    @Test fun `same app kind ranks higher`() {
        val m = PersonalMemory()
        repeat(5) { m.type("regards", group = AppGroup.EMAIL) }
        assertTrue(m.multiplier("regards", "reg", null, null, AppGroup.EMAIL, t0) >
            m.multiplier("regards", "reg", null, null, AppGroup.CHAT, t0))
    }

    @Test fun `save and load keeps everything`() {
        val m = PersonalMemory()
        repeat(3) { m.type("please find the attached quotation", group = AppGroup.EMAIL) }
        m.onCorrectionUndone("seri", "series", t0)
        m.setBlocked("junk", true)
        val bytes = ByteArrayOutputStream().also { DataOutputStream(it).use { o -> m.writeTo(o) } }.toByteArray()
        val n = PersonalMemory()
        DataInputStream(ByteArrayInputStream(bytes)).use { n.readFrom(it) }
        assertEquals(m.wordCount, n.wordCount)
        assertEquals(m.sequenceCount, n.sequenceCount)
        assertEquals(m.nextWords("attached", "the", AppGroup.EMAIL, t0, 3), n.nextWords("attached", "the", AppGroup.EMAIL, t0, 3))
        assertTrue(n.isBlocked("junk"))
        assertEquals(m.multiplier("series", "seri", null, null, AppGroup.CHAT, t0), n.multiplier("series", "seri", null, null, AppGroup.CHAT, t0), 1e-9)
    }

    @Test fun `store stays within its size limits`() {
        val m = PersonalMemory(maxWords = 100, maxSequences = 200)
        for (i in 0 until 500) m.learnWord("word$i" + "x", if (i > 0) "word${i - 1}x" else null, null, AppGroup.OTHER, false, t0 + i)
        assertTrue(m.wordCount <= 150) // safety net while typing
        m.pruneIfNeeded(t0 + 500) // the normal clean-up when the keyboard closes
        assertTrue(m.wordCount <= 100)
        assertTrue(m.sequenceCount <= 200)
    }

    @Test fun `a thousand look-ups on a full memory are fast`() {
        val m = PersonalMemory()
        for (i in 0 until 20_000) m.learnWord("w${i}abc", "w${i / 2}abc", null, AppGroup.OTHER, false, t0)
        for (i in 0 until 20_000) m.learnWord("w${i}abc", "w${i / 2}abc", null, AppGroup.OTHER, false, t0)
        val start = System.nanoTime()
        repeat(1000) { m.completions("w1", "w5abc", null, AppGroup.OTHER, t0, 3) }
        val perCallMs = (System.nanoTime() - start) / 1e6 / 1000
        assertTrue("completions took $perCallMs ms", perCallMs < 20)
    }
}
