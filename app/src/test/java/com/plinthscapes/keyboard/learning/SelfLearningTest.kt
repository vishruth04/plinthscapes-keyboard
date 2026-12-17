// SPDX-License-Identifier: GPL-3.0-only
package com.plinthscapes.keyboard.learning

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

class SelfLearningTest {
    private val day = 24L * 3600
    private val now = 1_800_000_000L

    private fun commit(sec: Long, word: String, ctx: List<String> = emptyList(), method: Int = JournalEvent.METHOD_TYPED,
                       chosen: Int = -1, cands: List<JournalCandidate> = emptyList(), typed: String = "") =
        JournalEvent(sec, JournalEvent.COMMIT, AppGroup.CHAT.ordinal, ctx, word, typed, method, false, chosen, cands)

    @Test fun `journal events survive a write and read`() {
        val events = listOf(
            commit(now, "slab", listOf("the", "pour"), JournalEvent.METHOD_PICKED, 0,
                listOf(JournalCandidate("slab", 1.5), JournalCandidate("slap", 1.2)), "sl"),
            commit(now + 5, "concrete", listOf("slab"), JournalEvent.METHOD_SWIPED, 1,
                listOf(JournalCandidate("concrete", 0.9, shape = 0.8f, location = 0.7f, freq = 0.5f, ends = 0.1f, prior = 0.2f))),
            JournalEvent(now + 9, JournalEvent.UNDO, AppGroup.CHAT.ordinal, emptyList(), "cement", "cemnet"),
        )
        val bytes = ByteArrayOutputStream().also { JournalCodec.write(events, DataOutputStream(it)) }.toByteArray()
        val back = JournalCodec.read(DataInputStream(ByteArrayInputStream(bytes)))
        assertEquals(3, back.size)
        assertEquals(listOf("the", "pour"), back[0].context)
        assertEquals("sl", back[0].typed)
        assertEquals(JournalEvent.METHOD_PICKED, back[0].method)
        assertEquals(2, back[0].candidates.size)
        assertEquals(0.8f, back[1].candidates[0].shape, 1e-6f)
        assertEquals(JournalEvent.UNDO, back[2].type)
        assertEquals("cemnet", back[2].typed)
    }

    @Test fun `privacy rules mask long numbers and skip payment apps`() {
        assertEquals("call # now", JournalPrivacy.mask("call 9876543210 now"))
        assertEquals("flat 12B", JournalPrivacy.mask("flat 12B"))
        assertFalse(JournalPrivacy.mayRecord("com.phonepe.app"))
        assertTrue(JournalPrivacy.mayRecord("com.whatsapp"))
    }

    @Test fun `weekly measures count picks, first suggestion right and saved letters`() {
        val s = TypingStats()
        s.record(commit(now, "concrete", method = JournalEvent.METHOD_PICKED, chosen = 0, typed = "con"))
        s.record(commit(now + 1, "slab", method = JournalEvent.METHOD_TYPED, chosen = 2, typed = "slab"))
        s.record(commit(now + 2, "cement", method = JournalEvent.METHOD_AUTOCORRECTED, typed = "cemnet"))
        s.record(JournalEvent(now + 3, JournalEvent.UNDO, AppGroup.CHAT.ordinal, emptyList(), "cement", "cemnet"))
        val w = s.latest(1).single()
        assertEquals(3L, w.commits)
        assertEquals(5L, w.saved)
        assertEquals(0.5, w.firstSuggestionRight, 1e-9)
        assertEquals(1.0, w.autocorrectUndone, 1e-9)
        val copy = TypingStats().also { it.decode(s.encode()) }
        assertEquals(3L, copy.latest(1).single().commits)
    }

    @Test fun `old words are archived instead of deleted and come back with their history`() {
        val m = PersonalMemory(maxWords = 10)
        val t = now
        repeat(3) { m.learnWord("plinth", null, null, AppGroup.CHAT, false, t) }
        for (i in 0 until 12) m.learnWord("word$i", null, null, AppGroup.CHAT, false, t + day * 200)
        m.pruneIfNeeded(t + day * 200)
        assertTrue(m.archivedCount > 0)
        assertFalse(m.isKnown("plinth"))
        m.learnWord("plinth", null, null, AppGroup.CHAT, false, t + day * 201)
        assertTrue(m.isKnown("plinth")) // total 4 carried over from the archive
        val bytes = ByteArrayOutputStream().also { m.writeTo(DataOutputStream(it)) }.toByteArray()
        val copy = PersonalMemory(maxWords = 10).also { it.readFrom(DataInputStream(ByteArrayInputStream(bytes))) }
        assertEquals(m.archivedCount, copy.archivedCount)
    }

    @Test fun `four word context lifts the word that followed those three words`() {
        val m = PersonalMemory()
        repeat(5) {
            m.learnWord("pour", null, null, AppGroup.CHAT, true, now)
            m.learnWord("the", "pour", null, AppGroup.CHAT, false, now)
            m.learnWord("slab", "the", "pour", AppGroup.CHAT, false, now)
            m.learnWord("tomorrow", "slab", "the", AppGroup.CHAT, false, now, "pour")
            m.learnWord("clean", null, null, AppGroup.CHAT, true, now)
            m.learnWord("the", "clean", null, AppGroup.CHAT, false, now)
            m.learnWord("slab", "the", "clean", AppGroup.CHAT, false, now)
            m.learnWord("today", "slab", "the", AppGroup.CHAT, false, now, "clean")
        }
        val withPour = m.multiplier("tomorrow", "", "slab", "the", AppGroup.CHAT, now, "pour")
        val withClean = m.multiplier("tomorrow", "", "slab", "the", AppGroup.CHAT, now, "clean")
        assertTrue("$withPour > $withClean", withPour > withClean)
    }

    @Test fun `tuner waits until it has enough words`() {
        val events = List(50) { commit(now - it * 3600, "slab", cands = listOf(JournalCandidate("slab", 1.0), JournalCandidate("slap", 1.1)), chosen = 1) }
        val r = SelfTuner.tuneRanking(events, RankingParams(), now)
        assertFalse(r.adopted)
        assertTrue(r.message, r.message.contains("still collecting"))
    }

    @Test fun `swipe tuner adopts better weights only when the last two weeks agree`() {
        // the intended word always has the better shape but slightly weaker frequency
        fun swipe(sec: Long) = commit(sec, "slab", method = JournalEvent.METHOD_SWIPED, chosen = 1, cands = listOf(
            JournalCandidate("slap", 0.0, shape = 0f, freq = 0.12f),
            JournalCandidate("slab", 0.0, shape = 1f, freq = 0f)))
        val events = List(600) { swipe(now - 60 * day + it * 3600) } + List(250) { swipe(now - 10 * day + it * 600) }
        val bad = GlideWeights(shape = 0.1)
        val r = SelfTuner.tuneGlide(events, bad, now)
        assertTrue(r.message, r.adopted)
        assertTrue(r.chosen.shape / r.chosen.freq > 0.12)
        // already right: nothing to gain, keep current
        val keep = SelfTuner.tuneGlide(events, GlideWeights(), now)
        assertFalse(keep.adopted)
    }

    @Test fun `backup carries the typing journal`() {
        val m = PersonalMemory().also { repeat(2) { _ -> it.learnWord("plinth", null, null, AppGroup.CHAT, false, now) } }
        val events = listOf(JournalEvent(now, JournalEvent.COMMIT, 0, listOf("site"), "plinth", "plinth"),
            JournalEvent(now + 1, JournalEvent.COMMIT, 0, listOf("plinth"), "beam", "bea", JournalEvent.METHOD_PICKED))
        val plain = ByteArrayOutputStream().also { b -> java.io.DataOutputStream(java.util.zip.GZIPOutputStream(b)).use { JournalCodec.write(events, it) } }.toByteArray()
        val extra = ByteArrayOutputStream().also { b -> java.io.DataOutputStream(b).use { d ->
            d.write(byteArrayOf('P'.code.toByte(), 'S'.code.toByte(), 'K'.code.toByte(), 'J'.code.toByte(), 1)); d.writeInt(plain.size); d.write(plain) } }.toByteArray()
        val out = ByteArrayOutputStream()
        PlinthscapesBackup.write(m, "name=Vishruth", "correct horse".toCharArray(), out, mapOf("journal/2026-12" to extra))
        val copy = PersonalMemory()
        val c = PlinthscapesBackup.readAll(ByteArrayInputStream(out.toByteArray()), "correct horse".toCharArray(), copy)
        assertTrue(copy.isKnown("plinth"))
        assertEquals("name=Vishruth", c.snippets)
        assertEquals(listOf("plinth", "beam"), JournalStore.parsePlainMonth(c.extras["journal/2026-12"]!!).map { it.word })
    }

    @Test fun `nightly copies keep 30 days and one per month for a year`() {
        val start = java.time.LocalDate.of(2025, 1, 1)
        val names = (0 until 500).map { "plinthscapes-keyboard-${start.plusDays(it.toLong())}.pskb" }
        val keep = NightlyBackup.keep(names + "notes.txt")
        assertTrue(names.takeLast(30).all { it in keep })
        assertEquals(30 + 11, keep.size) // newest month already counted among the 30
        assertFalse("notes.txt" in keep)
    }
}
