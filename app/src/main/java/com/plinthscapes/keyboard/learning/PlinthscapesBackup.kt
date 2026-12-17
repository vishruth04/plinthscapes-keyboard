/*
 * Plinthscapes Keyboard - password-protected backup of what the keyboard learned (and the saved snippets).
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * The everyday memory file is locked to this phone's Keystore, so it cannot move to a new phone or survive
 * a reinstall with a new signing key. A backup file is instead locked with a password the owner chooses:
 * PBKDF2-HMAC-SHA256 (200,000 rounds, random salt) -> AES-256-GCM. Without the password the file is useless.
 *
 * Version 3 (0.7.1) is written and read piece by piece, so a backup of years of typing never has to fit in memory:
 *   "PSKB" | 3 | 16-byte salt | frames
 *   frame = [int length][12-byte IV][AES-GCM sealed piece of at most 256 KB]; each frame's extra authenticated data
 *   is the header, its number and whether it is the last one, so a cut-short, reordered or mixed file is refused.
 *   The pieces joined together are gzip(records): 'M' memory, 'S' snippets, 'J' one journal month (its plain chunks),
 *   'E' end.
 * Versions 1 and 2 (one sealed block: memory + snippets [+ named extras]) are still read.
 */
package com.plinthscapes.keyboard.learning

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object PlinthscapesBackup {
    private val MAGIC = byteArrayOf('P'.code.toByte(), 'S'.code.toByte(), 'K'.code.toByte(), 'B'.code.toByte())
    private const val VERSION: Byte = 3
    private const val ROUNDS = 200_000
    /** At least 8 characters; a long phrase is better (the password is all that protects a copied backup). */
    const val MIN_PASSWORD = 8
    private const val FRAME = 256 * 1024
    private const val MAX_MEMORY = 512 * 1024 * 1024
    private const val MAX_SNIPPETS = 4 * 1024 * 1024
    private const val MAX_CHUNK = 64 * 1024 * 1024

    class WrongPassword : IOException("wrong password or damaged backup")

    /** What a backup holds, for the old all-in-memory API. Extras: "journal/2026-12" -> exported month bytes. */
    class Contents(val snippets: String, val extras: Map<String, ByteArray>)

    /** Called while reading a backup, in file order: memory first, then the journal months; [done] only if complete. */
    interface Receiver {
        fun memory(raw: ByteArray)
        fun snippets(text: String)
        fun month(month: String, events: List<JournalEvent>)
    }

    // ------------------------------------------------------------------ writing

    /**
     * Writes a version 3 backup. [months] is called once with a writer for the journal: it should call
     * `writeMonth(name) { emit(chunk) }` for each month (chunks = plain JournalCodec gzip blocks), one at a time.
     */
    fun writeStream(memoryRaw: ByteArray, snippets: String, password: CharArray, out: OutputStream, months: (MonthWriter) -> Unit) {
        require(password.size >= MIN_PASSWORD) { "password too short" }
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val header = MAGIC + VERSION + salt
        out.write(header)
        val sealing = SealingOutputStream(out, key(password, salt), header)
        DataOutputStream(GZIPOutputStream(sealing, 64 * 1024)).use { d ->
            d.writeByte('M'.code); d.writeInt(memoryRaw.size); d.write(memoryRaw)
            val s = snippets.toByteArray(Charsets.UTF_8); d.writeByte('S'.code); d.writeInt(s.size); d.write(s)
            months(MonthWriter(d))
            d.writeByte('E'.code)
        }
    }

    class MonthWriter internal constructor(private val d: DataOutputStream) {
        fun writeMonth(month: String, chunks: ((ByteArray) -> Unit) -> Unit) {
            require(JournalStore.MONTH.matches(month))
            d.writeByte('J'.code); d.writeUTF(month)
            chunks { c -> d.writeInt(c.size); d.write(c) }
            d.writeInt(0)
        }
    }

    /** Old-style call (memory object + exported months), kept for tests and simple use. */
    fun write(memory: PersonalMemory, snippets: String, password: CharArray, out: OutputStream, extras: Map<String, ByteArray> = emptyMap()) {
        writeStream(memory.snapshotBytes(), snippets, password, out) { w ->
            for ((name, bytes) in extras) {
                if (!name.startsWith("journal/")) continue
                val input = DataInputStream(ByteArrayInputStream(bytes))
                input.skipBytes(5)
                w.writeMonth(name.removePrefix("journal/")) { emit ->
                    while (true) {
                        val len = try { input.readInt() } catch (e: EOFException) { break }
                        emit(ByteArray(len).also { input.readFully(it) })
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ reading

    /**
     * Reads a backup of any version and hands its parts to [receiver]. Throws [WrongPassword] for a wrong password,
     * and IOException if the file is damaged or incomplete (the receiver should only make the memory live after
     * this returns normally).
     */
    fun readStream(input: InputStream, password: CharArray, receiver: Receiver) {
        val head = ByteArray(5)
        try { DataInputStream(input).readFully(head) } catch (e: EOFException) { throw IOException("not a Plinthscapes Keyboard backup") }
        if (!head.copyOfRange(0, 4).contentEquals(MAGIC)) throw IOException("not a Plinthscapes Keyboard backup")
        val version = head[4]
        if (version > VERSION || version < 1) throw IOException("backup is from a newer version")
        if (version < 3) { readOld(head, input, password, receiver); return }
        val salt = ByteArray(16).also { DataInputStream(input).readFully(it) }
        val opening = OpeningInputStream(input, key(password, salt), head + salt)
        DataInputStream(GZIPInputStream(opening, 64 * 1024)).use { d ->
            var ended = false
            while (!ended) {
                when (d.readUnsignedByte().toChar()) {
                    'M' -> receiver.memory(readBlock(d, MAX_MEMORY).also { checkMemory(it) })
                    'S' -> receiver.snippets(readBlock(d, MAX_SNIPPETS).toString(Charsets.UTF_8))
                    'J' -> {
                        val month = d.readUTF()
                        if (!JournalStore.MONTH.matches(month)) throw IOException("bad month in backup")
                        val events = ArrayList<JournalEvent>()
                        while (true) {
                            val len = d.readInt()
                            if (len == 0) break
                            if (len < 0 || len > MAX_CHUNK) throw IOException("bad journal chunk in backup")
                            events += JournalStore.decode(ByteArray(len).also { d.readFully(it) })
                        }
                        receiver.month(month, events)
                    }
                    'E' -> ended = true
                    else -> throw IOException("unknown part in backup")
                }
            }
            if (!opening.sawLast) {
                // make sure the last frame was really there (the end marker could be followed by nothing else)
                while (d.read() >= 0) { }
                if (!opening.sawLast) throw IOException("backup is incomplete")
            }
        }
    }

    private fun readBlock(d: DataInputStream, max: Int): ByteArray {
        val len = d.readInt()
        if (len < 0 || len > max) throw IOException("bad length in backup")
        return ByteArray(len).also { d.readFully(it) }
    }

    private fun checkMemory(raw: ByteArray) {
        DataInputStream(ByteArrayInputStream(raw)).use { PersonalMemory().readFrom(it) }
    }

    private fun readOld(head: ByteArray, input: InputStream, password: CharArray, receiver: Receiver) {
        val all = head + input.readBytes()
        if (all.size < 4 + 1 + 16 + 12 + 16) throw IOException("not a Plinthscapes Keyboard backup")
        val salt = all.copyOfRange(5, 21)
        val iv = all.copyOfRange(21, 33)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(password, salt), GCMParameterSpec(128, iv))
        cipher.updateAAD(MAGIC + all[4])
        val plain = try { cipher.doFinal(all, 33, all.size - 33) } catch (e: AEADBadTagException) { throw WrongPassword() }
        DataInputStream(GZIPInputStream(ByteArrayInputStream(plain))).use { d ->
            val mem = readBlock(d, MAX_MEMORY).also { checkMemory(it) }
            val snippets = readBlock(d, MAX_SNIPPETS).toString(Charsets.UTF_8)
            val months = LinkedHashMap<String, List<JournalEvent>>()
            if (all[4] >= 2) {
                val n = d.readInt()
                if (n < 0 || n > 10_000) throw IOException("bad backup")
                repeat(n) {
                    val name = d.readUTF()
                    val bytes = readBlock(d, Int.MAX_VALUE - 8)
                    if (name.startsWith("journal/")) {
                        val month = name.removePrefix("journal/")
                        if (!JournalStore.MONTH.matches(month)) throw IOException("bad month in backup")
                        months[month] = JournalStore.parsePlainMonth(bytes)
                    }
                }
            }
            receiver.memory(mem)
            receiver.snippets(snippets)
            months.forEach { (m, ev) -> receiver.month(m, ev) }
        }
    }

    /** Reads a backup into [memory] (replacing what it holds) and returns the saved snippets text. */
    fun read(input: InputStream, password: CharArray, memory: PersonalMemory): String = readAll(input, password, memory).snippets

    /**
     * Reads a whole backup into memory; [memory] is replaced only after the file was read completely and correctly.
     * Journal months come back as exported month bytes ("journal/2026-12").
     */
    fun readAll(input: InputStream, password: CharArray, memory: PersonalMemory): Contents {
        var mem: ByteArray? = null
        var snippets = ""
        val extras = LinkedHashMap<String, ByteArray>()
        readStream(input, password, object : Receiver {
            override fun memory(raw: ByteArray) { mem = raw }
            override fun snippets(text: String) { snippets = text }
            override fun month(month: String, events: List<JournalEvent>) {
                val b = ByteArrayOutputStream()
                DataOutputStream(b).use { d ->
                    d.write(byteArrayOf('P'.code.toByte(), 'S'.code.toByte(), 'K'.code.toByte(), 'J'.code.toByte(), 1))
                    val plain = ByteArrayOutputStream().also { p -> DataOutputStream(GZIPOutputStream(p)).use { JournalCodec.write(events, it) } }.toByteArray()
                    d.writeInt(plain.size); d.write(plain)
                }
                extras["journal/$month"] = b.toByteArray()
            }
        })
        val raw = mem ?: throw IOException("backup has no memory")
        DataInputStream(ByteArrayInputStream(raw)).use { memory.readFrom(it) }
        memory.markChanged()
        return Contents(snippets, extras)
    }

    private fun key(password: CharArray, salt: ByteArray): SecretKeySpec {
        val f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val bytes = f.generateSecret(PBEKeySpec(password, salt, ROUNDS, 256)).encoded
        return SecretKeySpec(bytes, "AES")
    }

    private fun aad(header: ByteArray, index: Int, last: Boolean): ByteArray =
        header + byteArrayOf((index ushr 24).toByte(), (index ushr 16).toByte(), (index ushr 8).toByte(), index.toByte(), if (last) 1 else 0)

    /** Seals what is written in frames of [FRAME] bytes; the last frame is marked when the stream is closed. */
    private class SealingOutputStream(private val out: OutputStream, private val key: SecretKeySpec, private val header: ByteArray) : OutputStream() {
        private val buf = ByteArray(FRAME)
        private var n = 0
        private var index = 0
        private val random = SecureRandom()
        private var closed = false

        override fun write(b: Int) { if (n == FRAME) emit(false); buf[n++] = b.toByte() }
        override fun write(b: ByteArray, off: Int, len: Int) {
            var o = off; var left = len
            while (left > 0) {
                if (n == FRAME) emit(false)
                val k = minOf(left, FRAME - n)
                System.arraycopy(b, o, buf, n, k); n += k; o += k; left -= k
            }
        }
        private fun emit(last: Boolean) {
            val iv = ByteArray(12).also { random.nextBytes(it) }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            c.updateAAD(aad(header, index, last))
            val sealed = c.doFinal(buf, 0, n)
            val d = DataOutputStream(out)
            d.writeInt(12 + sealed.size); d.write(iv); d.write(sealed)
            index++; n = 0
        }
        override fun flush() = out.flush()
        override fun close() { if (closed) return; closed = true; emit(true); out.flush() }
    }

    /** Opens the frames written by [SealingOutputStream] one at a time, checking order and completeness. */
    private class OpeningInputStream(input: InputStream, private val key: SecretKeySpec, private val header: ByteArray) : InputStream() {
        private val d = DataInputStream(input)
        private var buf = ByteArray(0)
        private var pos = 0
        private var index = 0
        var sawLast = false
            private set

        private fun next(): Boolean {
            if (sawLast) return false
            val len = try { d.readInt() } catch (e: EOFException) { throw IOException("backup is incomplete") }
            if (len < 12 + 16 || len > FRAME + 12 + 16) throw IOException("damaged backup")
            val frame = ByteArray(len).also { d.readFully(it) }
            fun open(last: Boolean): ByteArray? = try {
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, frame, 0, 12))
                c.updateAAD(aad(header, index, last))
                c.doFinal(frame, 12, len - 12)
            } catch (e: AEADBadTagException) { null }
            val notLast = open(false)
            val plain = notLast ?: open(true)?.also { sawLast = true }
                ?: if (index == 0) throw WrongPassword() else throw IOException("damaged backup")
            buf = plain; pos = 0; index++
            return true
        }

        override fun read(): Int {
            while (pos >= buf.size) if (!next()) return -1
            return buf[pos++].toInt() and 0xff
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (pos >= buf.size) if (!next()) return -1
            val k = minOf(len, buf.size - pos)
            System.arraycopy(buf, pos, b, off, k); pos += k
            return k
        }
    }
}
