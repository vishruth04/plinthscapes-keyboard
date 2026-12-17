package com.plinthscapes.keyboard.learning

import com.plinthscapes.keyboard.chips.SmartChips
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec

/** Tests for the 0.7.1 fixes from the ChatGPT line-by-line review (KB-01 .. KB-20). */
@RunWith(RobolectricTestRunner::class)
class Version071Test {
    private val now = 1_765_000_000L // Dec 2025
    private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
    private val otherKey = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")

    private fun tempDir(): File = Files.createTempDirectory("ps071").toFile()
    private fun journal(dir: File) = JournalStore(dir, { key }, { null })
    private fun commit(word: String, at: Long, seq: Long = 0) = JournalEvent(at, JournalEvent.COMMIT, 0, emptyList(), word, word, seq = seq)

    // ---------------------------------------------------------------- KB-01 replay exactly once

    @Test fun `replay takes exactly the events after the memory file's number`() {
        val events = listOf(commit("a", now, 1), commit("b", now, 2), commit("c", now, 3), commit("c", now, 3), commit("d", now - 99, 4))
        assertEquals(listOf("c", "d"), PlinthscapesLearning.eventsToReplay(events, 2, null).map { it.word })
        // same second, clock turned back: the number decides, not the time
        assertEquals(listOf("d"), PlinthscapesLearning.eventsToReplay(events, 3, null).map { it.word })
    }

    @Test fun `0_7_0 files replay old events by time and every new numbered event`() {
        val events = listOf(commit("old", now - 10), commit("after", now + 5), commit("new", now - 50, 7))
        assertEquals(listOf("after", "new"), PlinthscapesLearning.eventsToReplay(events, -1, now).map { it.word })
        assertEquals(listOf("new"), PlinthscapesLearning.eventsToReplay(events, -1, null).map { it.word })
    }

    @Test fun `memory file carries its event number`() {
        val dir = tempDir()
        val store = MemoryStore(dir, { key }, { key })
        val m = PersonalMemory().also { repeat(2) { _ -> it.learnWord("plinth", null, null, AppGroup.CHAT, false, now) } }
        store.save(m.snapshotBytes(), 42, now)
        val back = PersonalMemory()
        val info = store.load(back)!!
        assertEquals(42, info.cursor)
        assertTrue(back.isKnown("plinth"))
        // a file locked with another key is refused, and a copy can be kept aside
        try { MemoryStore(dir, { otherKey }, { otherKey }).load(PersonalMemory()); fail() } catch (e: Exception) { }
        assertNotNull(store.preserveUnreadable())
    }

    // ---------------------------------------------------------------- KB-02 / KB-09 journal file

    @Test fun `half-written chunk is moved aside and later chunks stay readable`() {
        val dir = tempDir()
        val j = journal(dir)
        j.append(listOf(commit("one", now, 1)))
        val f = j.monthFile(JournalStore.monthOf(now))
        // a crash in the middle of the next chunk: a length that promises more than was written
        RandomAccessFile(f, "rw").use { it.seek(it.length()); it.writeInt(500); it.write(ByteArray(40)) }
        val fresh = journal(dir) // a new process
        fresh.append(listOf(commit("two", now, 2)))
        fresh.append(listOf(commit("three", now, 3)))
        val r = journal(dir).readReport()
        assertEquals(listOf("one", "two", "three"), r.events.map { it.word })
        assertEquals(0, r.unreadableChunks)
        assertTrue(dir.resolve("journal").list()!!.any { it.contains(".recovery-") })
    }

    @Test fun `events keep their numbers through the journal`() {
        val dir = tempDir()
        journal(dir).append(listOf(commit("a", now, 5), commit("b", now, 6)))
        assertEquals(listOf(5L, 6L), journal(dir).read().map { it.seq })
    }

    @Test fun `merging a backup month keeps everything on the phone and adds the rest once`() {
        val dir = tempDir()
        val j = journal(dir)
        val month = JournalStore.monthOf(now)
        j.append(listOf(commit("phone", now, 1), commit("both", now + 1, 2)))
        j.mergeMonth(month, listOf(commit("both", now + 1), commit("backup", now + 2)))
        assertEquals(listOf("phone", "both", "backup"), j.read().map { it.word })
        j.mergeMonth(month, listOf(commit("backup", now + 2))) // again: nothing doubles
        assertEquals(3, j.read().size)
        j.append(listOf(commit("later", now + 3, 3)))
        assertEquals(4, journal(dir).read().size)
    }

    @Test fun `a month with chunks this phone cannot open is not rewritten`() {
        val dir = tempDir()
        journal(dir).append(listOf(commit("secret", now, 1)))
        val other = JournalStore(dir, { otherKey }, { null })
        try { other.mergeMonth(JournalStore.monthOf(now), listOf(commit("x", now))); fail() } catch (e: IOException) { }
        assertEquals(listOf("secret"), journal(dir).read().map { it.word })
    }

    // ---------------------------------------------------------------- KB-04 / KB-12 backups

    private fun backupBytes(months: Int, pw: String = "correct horse"): ByteArray {
        val m = PersonalMemory().also { repeat(2) { _ -> it.learnWord("plinth", null, null, AppGroup.CHAT, false, now) } }
        val out = ByteArrayOutputStream()
        PlinthscapesBackup.writeStream(m.snapshotBytes(), "addr = Chennai", pw.toCharArray(), out) { w ->
            repeat(months) { i ->
                w.writeMonth(String.format("2026-%02d", i + 1)) { emit ->
                    // big months: the file spans many frames
                    val events = List(3000) { k -> commit("word${k % 300}", now + k, k.toLong()) }
                    emit(ByteArrayOutputStream().also { b -> java.io.DataOutputStream(java.util.zip.GZIPOutputStream(b)).use { JournalCodec.write(events, it) } }.toByteArray())
                }
            }
        }
        return out.toByteArray()
    }

    private class Collect : PlinthscapesBackup.Receiver {
        var memory: ByteArray? = null; var snippets: String? = null; val months = ArrayList<String>()
        override fun memory(raw: ByteArray) { memory = raw }
        override fun snippets(text: String) { snippets = text }
        override fun month(month: String, events: List<JournalEvent>) { months += month; assertEquals(3000, events.size) }
    }

    @Test fun `version 3 backup reads back piece by piece`() {
        val bytes = backupBytes(3)
        val c = Collect()
        PlinthscapesBackup.readStream(ByteArrayInputStream(bytes), "correct horse".toCharArray(), c)
        assertEquals(listOf("2026-01", "2026-02", "2026-03"), c.months)
        assertEquals("addr = Chennai", c.snippets)
        assertNotNull(c.memory)
    }

    @Test fun `cut-short or tampered backup is refused and wrong password is reported`() {
        val bytes = backupBytes(2)
        try { PlinthscapesBackup.readStream(ByteArrayInputStream(bytes), "wrong password".toCharArray(), Collect()); fail() }
        catch (e: PlinthscapesBackup.WrongPassword) { }
        for (cut in listOf(bytes.size - 1, bytes.size - 40, bytes.size / 2)) {
            try { PlinthscapesBackup.readStream(ByteArrayInputStream(bytes.copyOf(cut)), "correct horse".toCharArray(), Collect()); fail("cut at $cut") }
            catch (e: IOException) { assertFalse(e is PlinthscapesBackup.WrongPassword) }
        }
        val tampered = bytes.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
        try { PlinthscapesBackup.readStream(ByteArrayInputStream(tampered), "correct horse".toCharArray(), Collect()); fail() } catch (e: IOException) { }
    }

    @Test fun `short passwords are refused`() {
        try { backupBytes(0, "short12"); fail() } catch (e: IllegalArgumentException) { }
    }

    // ---------------------------------------------------------------- KB-10 Kneser-Ney sums to 1

    @Test fun `next-word probabilities add up to one, also with faded and pruned counts`() {
        val m = PersonalMemory(maxSequences = 40)
        val vocab = listOf("visit", "office", "work", "plan", "beam", "slab", "column", "drawing")
        var t = now
        repeat(12) { i -> m.learnWord(vocab[i % vocab.size], "site", null, AppGroup.CHAT, false, t); t += 3600 }
        m.learnWord("visit", "site", null, AppGroup.CHAT, false, t + 200L * 24 * 3600) // everything else has faded far below 1
        vocab.forEach { m.learnWord(it, "other", null, AppGroup.CHAT, false, t) }
        val at = t + 200L * 24 * 3600
        val f = PersonalMemory::class.java.getDeclaredMethod("contextProbability", String::class.java, String::class.java, String::class.java, Long::class.javaPrimitiveType, String::class.java)
        f.isAccessible = true
        val sum = vocab.sumOf { f.invoke(m, it, "site", null, at, null) as Double }
        assertEquals(1.0, sum, 0.02)
        m.prune(at)
        val sum2 = vocab.sumOf { f.invoke(m, it, "site", null, at, null) as Double }
        assertTrue("sum after prune $sum2", sum2 <= 1.0 + 1e-9)
    }

    // ---------------------------------------------------------------- KB-11 tuning evidence

    @Test fun `an undone autocorrection counts as the typed word`() {
        val auto = JournalEvent(now, JournalEvent.COMMIT, 0, emptyList(), "site", "sitr", JournalEvent.METHOD_AUTOCORRECTED, false, 0,
            listOf(JournalCandidate("site", 10.0), JournalCandidate("sitr", 5.0)))
        val undo = JournalEvent(now + 3, JournalEvent.UNDO, 0, emptyList(), "site", "sitr")
        assertEquals("sitr", SelfTuner.intendedWords(listOf(auto, undo))[auto])
        assertTrue(SelfTuner.intendedWords(listOf(auto)).isEmpty())
    }

    @Test fun `a new setting must win clearly, not by a hair`() {
        fun score(ranks: List<Int>) = Score().also { s -> ranks.forEach { s.add(it) } }
        val base = score(List(300) { if (it % 2 == 0) 0 else 3 })
        val hair = score(List(300) { if (it % 2 == 0 || it == 1 || it == 3) 0 else 3 })
        val clear = score(List(300) { if (it % 2 == 0 || it % 6 == 1) 0 else 3 })
        assertFalse(SelfTuner.clearlyBetter(hair, base))
        assertTrue(SelfTuner.clearlyBetter(clear, base))
    }

    @Test fun `tuning ranks negative scores the way the keyboard does`() {
        assertEquals(-50.0, PersonalMemory.adjustScore(-100.0, 2.0), 1e-9)
        assertEquals(200.0, PersonalMemory.adjustScore(100.0, 2.0), 1e-9)
    }

    // ---------------------------------------------------------------- KB-20 memory details

    @Test fun `deleting a word right after typing also undoes its app and capital counts`() {
        val m = PersonalMemory()
        m.learnWord("Plinthscapes", "at", null, AppGroup.CHAT, false, now)
        m.learnWord("Plinthscapes", "at", null, AppGroup.EMAIL, false, now + 1)
        m.onWordDeleted("Plinthscapes", now + 2)
        val email = m.multiplier("plinthscapes", "", null, null, AppGroup.EMAIL, now + 3)
        val chat = m.multiplier("plinthscapes", "", null, null, AppGroup.CHAT, now + 3)
        assertTrue(chat > email) // the e-mail use was taken back
    }

    @Test fun `blocking is kept in the journal and survives a rebuild`() {
        val m = PersonalMemory()
        repeat(3) { m.learnWord("teh", null, null, AppGroup.CHAT, false, now) }
        JournalReplay.apply(m, JournalEvent(now + 1, JournalEvent.BLOCK, 0, emptyList(), "teh", ""))
        assertTrue(m.isBlocked("teh"))
        JournalReplay.apply(m, JournalEvent(now + 2, JournalEvent.UNBLOCK, 0, emptyList(), "teh", ""))
        assertFalse(m.isBlocked("teh"))
    }

    @Test fun `blocking changes the swipe cache key`() {
        val m = PersonalMemory()
        val g = m.blockGeneration
        m.setBlocked("teh", true)
        assertTrue(m.blockGeneration > g)
    }

    // ---------------------------------------------------------------- KB-15 calculator, privacy masks

    private fun chipTexts(text: String) = SmartChips.compute(text).map { it.text }

    @Test fun `calculator keeps a leading minus or decimal point`() {
        assertEquals("-10", chipTexts("-5*2=").first())
        assertEquals("1", chipTexts(".5*2=").first())
        assertEquals("36", chipTexts("Room-12*3=").first()) // a hyphen inside a word is not a minus
        assertEquals("10", chipTexts("5X2=").first())
        assertEquals("1,59,30,000", chipTexts("Rs.15930000=").first().removePrefix("₹"))
    }

    @Test fun `grouped numbers are masked too`() {
        assertEquals("card #", JournalPrivacy.mask("card 4111 1111 1111 1111"))
        assertEquals("ac #", JournalPrivacy.mask("ac 12-34-56-78"))
        assertEquals("flat 12B", JournalPrivacy.mask("flat 12B"))
        assertNull(null)
    }
}
