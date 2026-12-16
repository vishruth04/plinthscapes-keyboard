// SPDX-License-Identifier: GPL-3.0-only
package com.plinthscapes.keyboard.tamil

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TanglishTest {
    @Test fun commonWords() {
        Tanglish.learned.clear()
        val cases = mapOf(
            "romba" to "ரொம்ப", "irukku" to "இருக்கு", "veedu" to "வீடு", "naan" to "நான்", "enna" to "என்ன",
            "nalla" to "நல்ல", "thambi" to "தம்பி", "pongal" to "பொங்கல்", "vandhaan" to "வந்தான்", "amma" to "அம்ம",
            "vanakkam" to "வனக்கம்", "seri" to "செரி", "kaasu" to "காசு", "veLLam" to "வெள்ளம்", "pazham" to "பழம்",
            "aiyaa" to "ஐயா", "oor" to "ஊர்", "enga" to "எங்க", "maNNu" to "மண்ணு", "kadai" to "கடை",
        )
        for ((t, ta) in cases) assertEquals(t, ta, Tanglish.toTamil(t))
    }

    @Test fun picksAreRemembered() {
        Tanglish.learned["vanakkam"] = "வணக்கம்"
        assertEquals("வணக்கம்", Tanglish.toTamil("Vanakkam"))
        Tanglish.learned.clear()
    }

    @Test fun nonLettersGiveNothing() {
        assertNull(Tanglish.toTamil("a1"))
        assertNull(Tanglish.toTamil("x"))
    }
}
