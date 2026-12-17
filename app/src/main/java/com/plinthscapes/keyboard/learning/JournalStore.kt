/*
 * Plinthscapes Keyboard - encrypted monthly files for the typing journal.
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * files/plinthscapes/journal/2026-12.pskj: "PSKJ" | version | chunks. Each chunk is
 * [int length][12-byte IV][AES-256-GCM sealed gzip(JournalCodec events)], appended and never rewritten,
 * so a crash can at worst cut the last chunk short; readers skip a damaged chunk and keep going.
 * The key is the phone-bound Keystore key; password-locked backups carry the plain chunks instead.
 */
package com.plinthscapes.keyboard.learning

import android.content.Context
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

class JournalStore(context: Context) {
    private val root = File(context.filesDir, "plinthscapes")
    private val dir = File(root, "journal")
    private val random = java.security.SecureRandom()

    /** Seal with the fast data key (chunks written before 0.7 used the Keystore key and are still read). */
    private fun seal(plain: ByteArray): ByteArray {
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, MemoryStore.dataKey(root), GCMParameterSpec(128, iv))
        return iv + cipher.doFinal(plain)
    }

    fun months(): List<String> = (dir.list() ?: emptyArray()).filter { it.endsWith(EXT) }.map { it.removeSuffix(EXT) }.sorted()

    /** Adds events to their month files. */
    @Synchronized
    fun append(events: List<JournalEvent>) {
        if (events.isEmpty()) return
        dir.mkdirs()
        events.groupBy { monthOf(it.seconds) }.forEach { (month, list) ->
            val f = File(dir, month + EXT)
            val plain = ByteArrayOutputStream().also { b -> DataOutputStream(GZIPOutputStream(b)).use { JournalCodec.write(list, it) } }.toByteArray()
            val sealed = seal(plain)
            FileOutputStream(f, true).use { fo ->
                val out = DataOutputStream(fo)
                if (f.length() == 0L) { out.write(MAGIC); out.writeByte(VERSION.toInt()) }
                out.writeInt(sealed.size); out.write(sealed); out.flush()
                fo.fd.sync()
            }
        }
    }

    /** All events of the given months (all months if null), oldest first. Damaged chunks are skipped. */
    @Synchronized
    fun read(months: List<String>? = null): List<JournalEvent> {
        val out = ArrayList<JournalEvent>()
        for (m in months ?: months()) plainChunks(m).forEach { chunk ->
            try { out += DataInputStream(GZIPInputStream(ByteArrayInputStream(chunk))).use { JournalCodec.read(it) } } catch (e: Exception) { }
        }
        return out.sortedBy { it.seconds }
    }

    /** The month as plain (decrypted) chunks, for a password-locked backup. */
    @Synchronized
    fun exportPlain(month: String): ByteArray {
        val b = ByteArrayOutputStream()
        val out = DataOutputStream(b)
        out.write(MAGIC); out.writeByte(VERSION.toInt())
        plainChunks(month).forEach { out.writeInt(it.size); out.write(it) }
        return b.toByteArray()
    }

    /** Replaces a month with plain chunks from a backup, encrypting them for this phone. */
    @Synchronized
    fun importPlain(month: String, data: ByteArray) {
        require(Regex("\\d{4}-\\d{2}").matches(month))
        val input = DataInputStream(ByteArrayInputStream(data))
        val magic = ByteArray(4).also { input.readFully(it) }
        if (!magic.contentEquals(MAGIC)) return
        input.readByte()
        dir.mkdirs()
        val tmp = File(dir, "$month$EXT.tmp")
        DataOutputStream(FileOutputStream(tmp)).use { out ->
            out.write(MAGIC); out.writeByte(VERSION.toInt())
            while (true) {
                val len = try { input.readInt() } catch (e: EOFException) { break }
                val chunk = ByteArray(len).also { input.readFully(it) }
                val sealed = seal(chunk)
                out.writeInt(sealed.size); out.write(sealed)
            }
        }
        if (!tmp.renameTo(File(dir, month + EXT))) { File(dir, month + EXT).delete(); tmp.renameTo(File(dir, month + EXT)) }
    }

    fun sizeBytes(): Long = (dir.listFiles() ?: emptyArray()).sumOf { it.length() }

    fun deleteAll() { dir.listFiles()?.forEach { it.delete() } }

    private fun plainChunks(month: String): List<ByteArray> {
        val f = File(dir, month + EXT)
        if (!f.exists()) return emptyList()
        val out = ArrayList<ByteArray>()
        DataInputStream(f.inputStream().buffered()).use { input ->
            val magic = ByteArray(4)
            try { input.readFully(magic) } catch (e: EOFException) { return out }
            if (!magic.contentEquals(MAGIC)) return out
            input.readByte()
            val key = MemoryStore.dataKey(root)
            val legacy by lazy { MemoryStore.keystoreKey() }
            while (true) {
                val len = try { input.readInt() } catch (e: EOFException) { break }
                if (len < 13 || len > 64 * 1024 * 1024) break
                val sealed = ByteArray(len)
                try { input.readFully(sealed) } catch (e: EOFException) { break } // cut short by a crash: stop here
                fun open(k: javax.crypto.SecretKey): ByteArray? = try {
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, sealed, 0, 12))
                    cipher.doFinal(sealed, 12, sealed.size - 12)
                } catch (e: Exception) { null }
                (open(key) ?: open(legacy))?.let { out += it } // neither: damaged chunk, skip it and keep the rest
            }
        }
        return out
    }

    companion object {
        private val MAGIC = byteArrayOf('P'.code.toByte(), 'S'.code.toByte(), 'K'.code.toByte(), 'J'.code.toByte())
        private const val VERSION: Byte = 1
        const val EXT = ".pskj"

        fun monthOf(seconds: Long): String = YearMonth.from(Instant.ofEpochSecond(seconds).atZone(ZoneId.systemDefault())).toString()
    }
}
