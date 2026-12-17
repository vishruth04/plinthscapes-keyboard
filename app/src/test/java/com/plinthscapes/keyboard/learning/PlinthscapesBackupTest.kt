// SPDX-License-Identifier: GPL-3.0-only
package com.plinthscapes.keyboard.learning

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class PlinthscapesBackupTest {
    private val now = 1_800_000_000L

    @Test fun roundTripAndWrongPassword() {
        val m = PersonalMemory()
        repeat(3) { m.learnWord("shuttering", "the", null, AppGroup.CHAT, false, now) }
        val out = ByteArrayOutputStream()
        PlinthscapesBackup.write(m, "gst = 33ABC\naddr = Chennai", "secret12".toCharArray(), out)
        val bytes = out.toByteArray()
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains("shuttering")) // encrypted

        val restored = PersonalMemory()
        restored.learnWord("other", null, null, AppGroup.CHAT, true, now)
        try {
            PlinthscapesBackup.read(ByteArrayInputStream(bytes), "wrong123".toCharArray(), restored)
            throw AssertionError("wrong password accepted")
        } catch (e: PlinthscapesBackup.WrongPassword) { }
        assertTrue(restored.isKnown("other") || restored.wordCount == 1) // untouched

        val snippets = PlinthscapesBackup.read(ByteArrayInputStream(bytes), "secret12".toCharArray(), restored)
        assertEquals("gst = 33ABC\naddr = Chennai", snippets)
        assertTrue(restored.isKnown("shuttering"))
        assertEquals(0, restored.topWords(now, 10).count { it.first == "other" })
    }
}
