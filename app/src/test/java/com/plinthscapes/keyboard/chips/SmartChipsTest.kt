// SPDX-License-Identifier: GPL-3.0-only
package com.plinthscapes.keyboard.chips

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

class SmartChipsTest {
    private val day = LocalDate.of(2026, 12, 16)
    private val time = LocalTime.of(22, 5)
    private fun chips(s: String) = SmartChips.compute(s, day, time)
    private fun texts(s: String) = chips(s).map { it.text }

    @Test fun nothingWithoutEquals() {
        assertTrue(texts("1250*12").isEmpty())
        assertTrue(texts("").isEmpty())
        assertTrue(texts("hello =").isEmpty())
        assertTrue(texts("a=").isEmpty())
        assertTrue(texts("12=").isEmpty()) // small plain numbers: nothing to add
    }

    @Test fun calculations() {
        assertEquals(listOf("15,000", "15000", "Fifteen Thousand"), texts("Total 1250*12="))
        assertEquals("15,000", texts("1250 x 12=").first())
        assertEquals("15,000", texts("1250×12=").first())
        assertEquals("9,000", texts("50000*18%=").first())
        assertEquals("1,18,000", texts("100000+18%=").first())
        assertEquals("90,000", texts("100000-10%=").first())
        assertEquals("3,600", texts("(1000+200)*3=").first())
        assertEquals("33.33", texts("100/3=").first())
        assertEquals("1,50,000", texts("1,00,000+50,000=").first())
        assertEquals("Rupees Fifteen Thousand Only", texts("₹1250*12=")[2])
        // calculations keep what was typed and add the answer after the "="
        assertTrue(chips("1250*12=").all { it.deleteBefore == 0 })
    }

    @Test fun brokenExpressionsGiveNothing() {
        assertTrue(texts("5*/=").isEmpty())
        assertTrue(texts("(5+3=").isEmpty())
        assertTrue(texts("5/0=").isEmpty())
    }

    @Test fun amountsInIndianStyleAndWords() {
        val c = chips("Amount 159300=")
        assertEquals(listOf("1,59,300", "Rupees One Lakh Fifty-Nine Thousand Three Hundred Only", "1.59 lakh"), c.map { it.text })
        assertEquals(7, c.first().deleteBefore) // "159300=" is replaced
        assertEquals("₹1,59,30,000", texts("₹15930000=").first())
        assertEquals("One Crore Fifty-Nine Lakh Thirty Thousand Only", texts("Rs.15930000=")[1])
        assertEquals("Ninety-Nine Thousand Nine Hundred Ninety-Nine and Fifty Paise", SmartChips.inWords(99999.5))
        assertEquals("One Hundred Twenty-Three Crore", SmartChips.inWords(1_230_000_000.0))
    }

    @Test fun indianGrouping() {
        assertEquals("999", SmartChips.indian(999.0, 0))
        assertEquals("1,000", SmartChips.indian(1000.0, 0))
        assertEquals("12,34,567.50", SmartChips.indian(1234567.5, 2))
        assertEquals("-1,00,000", SmartChips.indian(-100000.0, 0))
    }

    @Test fun landAndLengthUnits() {
        assertEquals(listOf("111.48 sq.m", "2.75 cents"), texts("1200 sqft=").take(2))
        assertEquals("4,800 sq.ft", texts("2 grounds=").first())
        assertEquals("2,178 sq.ft", texts("5 cents=").first())
        assertTrue(texts("2400sqft=").contains("1 grounds"))
        assertEquals("1,076 sq.ft", texts("100 sqm=").first())
        assertEquals(listOf("3.66 m", "12'0\"", "3,658 mm"), texts("12 ft=").take(3))
        assertEquals("9.84 ft", texts("3m=")[0])
        assertTrue(chips("1200 sqft=").all { it.deleteBefore == 0 })
    }

    @Test fun datesAndTime() {
        assertEquals(listOf("16 Dec 2026", "16/12/2026", "Wednesday, 16 December 2026"), texts("Site visit today="))
        assertEquals(6, chips("today=").first().deleteBefore)
        assertEquals("17 Dec 2026", texts("tomorrow=").first())
        assertEquals(listOf("10:05 PM", "22:05"), texts("now="))
    }

    @Test fun snippets() {
        val sn = SmartChips.parseSnippets("gst = 33ABCDE1234F1Z5\naddr = Plinthscapes\\nChennai\nbad line\n= nothing")
        assertEquals(2, sn.size)
        val c = SmartChips.compute("Our GST is gst=", day, time, sn)
        assertEquals(listOf(Chip("33ABCDE1234F1Z5", 4)), c)
        assertEquals("Plinthscapes\nChennai", SmartChips.compute("ADDR=", day, time, sn).first().text)
        assertEquals("15,000", SmartChips.compute("1250*12=", day, time, sn).first().text) // calculator still works
    }
}
