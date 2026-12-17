// SPDX-License-Identifier: GPL-3.0-only
package com.plinthscapes.keyboard.learning

import com.plinthscapes.keyboard.words.TanglishPack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.util.zip.GZIPInputStream

class Version07Test {
    private val day = 24L * 3600
    private val now = 1_800_000_000L

    private fun PersonalMemory.say(s: String, t: Long = now) {
        var p1: String? = null; var p2: String? = null; var p3: String? = null
        s.split(" ").forEachIndexed { i, w -> learnWord(w, p1, p2, AppGroup.CHAT, i == 0, t, p3); p3 = p2; p2 = p1; p1 = w }
    }

    @Test fun `prefix and next-word look-ups use the indexes`() {
        val m = PersonalMemory()
        repeat(3) { m.say("pour the slab"); m.say("pour the plinth beam"); m.say("plinthscapes office") }
        assertEquals(setOf("plinth", "plinthscapes"), m.completions("plin", null, null, AppGroup.CHAT, now, 5).map { it.word.lowercase() }.toSet())
        assertTrue(m.completions("zz", null, null, AppGroup.CHAT, now, 5).isEmpty())
        assertEquals("the", m.nextWords("pour", null, AppGroup.CHAT, now, 3).first().word)
        m.clear()
        assertTrue(m.nextWords("pour", null, AppGroup.CHAT, now, 3).isEmpty())
        assertTrue(m.completions("plin", null, null, AppGroup.CHAT, now, 5).isEmpty())
    }

    @Test fun `faded sequences are swept and next words still work`() {
        val m = PersonalMemory()
        repeat(3) { m.say("old habit here", now - 3000 * day) }
        repeat(3) { m.say("site visit today") }
        val before = m.sequenceCount
        assertTrue(m.pruneIfNeeded(now))
        assertTrue(m.sequenceCount < before)
        assertTrue(m.nextWords("old", null, AppGroup.CHAT, now, 3).isEmpty())
        assertEquals("visit", m.nextWords("site", null, AppGroup.CHAT, now, 3).first().word)
    }

    @Test fun `a strong two-word habit is offered as a phrase`() {
        val m = PersonalMemory()
        repeat(4) { m.say("site visit at Ayapakkam tomorrow") }
        assertEquals("Ayapakkam tomorrow", m.phraseAfter("at", "visit", AppGroup.CHAT, now))
        m.say("site visit at Porur today"); m.say("site visit at Adyar now"); m.say("site visit at Tambaram later")
        m.say("site visit at Velachery soon")
        assertNull(m.phraseAfter("at", "visit", AppGroup.CHAT, now)) // no longer more than half the time
    }

    @Test fun `boost for a word that would replace the typed word is capped`() {
        val m = PersonalMemory()
        repeat(30) { m.say("cement") }
        val asCorrection = m.multiplier("cement", "cemnt", null, null, AppGroup.CHAT, now)
        val asTyped = m.multiplier("cement", "cement", null, null, AppGroup.CHAT, now)
        assertEquals(2.0, asCorrection, 1e-9)
        assertTrue(asTyped > asCorrection)
        assertEquals(RankingParams(), RankingParams.decode(RankingParams().encode()))
        assertEquals(2.0, RankingParams.decode("0.25,1.5,0.3,0.15,0.5,0.15,4.0")!!.maxCorrectionBoost, 0.0) // 0.5 files
    }

    @Test fun `autocorrect gets more careful when often undone`() {
        fun ev(i: Int, type: Int, method: Int = JournalEvent.METHOD_AUTOCORRECTED) =
            JournalEvent(now - i * 600L, type, 0, emptyList(), "word", "wrod", method)
        val many = List(50) { ev(it, JournalEvent.COMMIT) } + List(10) { ev(it, JournalEvent.UNDO) }
        assertEquals(0.02f, SelfTuner.tuneAutocorrect(many, 0f, now).first, 1e-6f)
        val few = List(20) { ev(it, JournalEvent.COMMIT) }
        assertEquals(0f, SelfTuner.tuneAutocorrect(few, 0f, now).first, 0f)
        val clean = List(150) { ev(it, JournalEvent.COMMIT) }
        assertEquals(-0.01f, SelfTuner.tuneAutocorrect(clean, 0f, now).first, 1e-6f)
        assertEquals(0.15f, SelfTuner.tuneAutocorrect(many, 0.15f, now).first, 1e-6f)
    }

    @Test fun `emails and UPI IDs are masked and extra apps skipped`() {
        assertEquals("pay @ now", JournalPrivacy.mask("pay vishruth@okaxis now"))
        assertEquals("mail @", JournalPrivacy.mask("mail someone.name@gmail.com"))
        JournalPrivacy.extraNeverRecord = setOf("com.example.secret")
        assertFalse(JournalPrivacy.mayRecord("com.example.secret"))
        assertTrue(JournalPrivacy.mayRecord("com.whatsapp"))
        JournalPrivacy.extraNeverRecord = emptySet()
    }

    @Test fun `tanglish list offers words and respects the user's spelling`() {
        assertTrue(TanglishPack.size > 3000)
        assertTrue(TanglishPack.contains("romba"))
        assertTrue(TanglishPack.chatWords().contains("seri"))
        assertTrue(TanglishPack.completions("ro", 3).isEmpty()) // needs 3 letters
        assertEquals("romba", TanglishPack.completions("rom", 1).first())
        assertEquals(TanglishPack.variantKey("vandhu"), TanglishPack.variantKey("vanthu"))
        assertEquals(TanglishPack.variantKey("irukku"), TanglishPack.variantKey("iruku"))
        assertFalse(TanglishPack.variantKey("seri") == TanglishPack.variantKey("sari"))
        TanglishPack.noteUserWord("rombaa")
        assertEquals("rombaa", TanglishPack.completions("rom", 1).first())
    }

    @Test fun `replay bench measures ranking on past typing`() {
        val events = List(300) { i ->
            JournalEvent(now + i, JournalEvent.COMMIT, 0, listOf("the"), "slab", "sl", JournalEvent.METHOD_PICKED, false, 1,
                listOf(JournalCandidate("slap", 1.2), JournalCandidate("slab", 1.0)))
        }
        val r = ReplayBench.run(events)
        assertEquals(300, r.withOffer)
        assertTrue("personal memory should lift slab: $r", r.top1Rate > 0.9)
    }

    /**
     * Owner's real data: PSKB_FILE=/path/backup.pskb PSKB_PASSWORD=... ./gradlew :app:testDebugUnitTest --tests '*Version07Test*'
     * Skipped when not set.
     */
    @Test fun `bench on a backup file`() {
        val path = System.getenv("PSKB_FILE"); val pw = System.getenv("PSKB_PASSWORD")
        Assume.assumeTrue(path != null && pw != null)
        val c = PlinthscapesBackup.readAll(File(path!!).inputStream(), pw!!.toCharArray(), PersonalMemory())
        val events = ArrayList<JournalEvent>()
        for ((name, bytes) in c.extras) if (name.startsWith("journal/")) {
            val input = DataInputStream(ByteArrayInputStream(bytes)); input.skipBytes(5)
            while (input.available() > 0) {
                val chunk = ByteArray(input.readInt()).also { input.readFully(it) }
                events += JournalCodec.read(DataInputStream(GZIPInputStream(ByteArrayInputStream(chunk))))
            }
        }
        println("BENCH default settings: " + ReplayBench.run(events))
    }
}
