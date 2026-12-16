// SPDX-License-Identifier: GPL-3.0-only
package com.plinthscapes.keyboard.words

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WordPackTest {
    @Test fun lookups() {
        assertTrue(WordPack.size > 200)
        assertTrue(WordPack.contains("shuttering"))
        assertTrue(WordPack.contains("CMDA"))
        assertEquals("shuttering", WordPack.completions("shut", 3).first())
        assertTrue(WordPack.completions("Plin", 3).contains("Plinthscapes"))
        assertTrue(WordPack.completions("s", 3).isEmpty())
        assertTrue(WordPack.all().none { '.' in it })
    }
}
