/*
 * Plinthscapes Keyboard - encrypted monthly files for the typing journal.
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * files/plinthscapes/journal/2026-12.pskj: "PSKJ" | version | chunks. Each chunk is
 * [int length][12-byte IV][AES-256-GCM sealed gzip(JournalCodec events)], appended and never rewritten.
 * Before appending, the end of the file is checked: if a crash left a half-written chunk, that piece is moved
 * aside to a ".recovery-*" file and the new chunk starts at the last good boundary, so later chunks stay readable.
 * The key is the data key (MemoryStore.dataKey); chunks from before 0.7 used the Keystore key and are still read.
 * Password-locked backups carry the plain chunks instead.
 */
package com.plinthscapes.keyboard.learning

import android.content.Context
import android.util.AtomicFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class JournalStore(
    private val root: File,
    /** The data key; tests pass their own. */
    private val key: () -> SecretKey = { MemoryStore.dataKey(root) },
    private val legacyKey: () -> SecretKey? = { try { MemoryStore.keystoreKey() } catch (e: Exception) { null } },
) {
    constructor(context: Context) : this(File(context.filesDir, "plinthscapes"))

    private val dir = File(root, "journal")
    private val random = java.security.SecureRandom()
    /** Files whose end was checked in this process, with the length at that time. */
    private val checkedEnds = HashMap<String, Long>()

    /** What a read found: the events, and how many chunks could not be opened (wrong key or damage). */
    class ReadResult(val events: List<JournalEvent>, val unreadableChunks: Int)

    /** Seal with the fast data key (chunks written before 0.7 used the Keystore key and are still read). */
    private fun seal(plain: ByteArray): ByteArray {
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(), GCMParameterSpec(128, iv))
        return iv + cipher.doFinal(plain)
    }

    fun months(): List<String> = (dir.list() ?: emptyArray()).filter { it.endsWith(EXT) && MONTH.matches(it.removeSuffix(EXT)) }
        .map { it.removeSuffix(EXT) }.sorted()

    fun monthFile(month: String) = File(dir, month + EXT)

    /**
     * Adds events to their month files. Either all of them are added or, if something fails, the files are cut
     * back to where they were and the error is thrown (so the caller can safely try the same events again).
     */
    @Synchronized
    fun append(events: List<JournalEvent>) {
        if (events.isEmpty()) return
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("could not create the journal folder")
        val written = LinkedHashMap<File, Long>()
        try {
            for ((month, list) in events.groupBy { monthOf(it.seconds) }) {
                val plain = ByteArrayOutputStream().also { b -> DataOutputStream(GZIPOutputStream(b)).use { JournalCodec.write(list, it) } }.toByteArray()
                val sealed = seal(plain)
                val f = monthFile(month)
                RandomAccessFile(f, "rw").use { raf ->
                    val end = goodEnd(f, raf)
                    written[f] = end
                    raf.seek(end)
                    val frame = ByteArrayOutputStream(sealed.size + 4).also { b -> DataOutputStream(b).use { it.writeInt(sealed.size); it.write(sealed) } }.toByteArray()
                    raf.write(frame)
                    raf.fd.sync()
                    checkedEnds[f.name] = end + frame.size
                }
            }
        } catch (e: Exception) {
            for ((f, len) in written.entries.reversed()) {
                try { RandomAccessFile(f, "rw").use { it.setLength(len); it.fd.sync() }; checkedEnds[f.name] = len } catch (e2: Exception) { e.addSuppressed(e2); checkedEnds.remove(f.name) }
            }
            throw e
        }
    }

    /**
     * Where the next chunk may start: after the header and the last complete chunk. A half-written tail (from a crash
     * or a full disk) is copied aside to a recovery file and cut off, so it cannot hide the chunks written after it.
     */
    private fun goodEnd(f: File, raf: RandomAccessFile): Long {
        val length = raf.length()
        checkedEnds[f.name]?.let { if (it == length) return length }
        if (length < 5) {
            raf.setLength(0); raf.seek(0)
            raf.write(MAGIC); raf.writeByte(VERSION.toInt()); raf.fd.sync()
            checkedEnds[f.name] = 5
            return 5
        }
        raf.seek(0)
        val magic = ByteArray(4).also { raf.readFully(it) }
        if (!magic.contentEquals(MAGIC)) throw IOException("journal file ${f.name} has an unknown format")
        raf.readUnsignedByte()
        var end = 5L
        while (end + 4 <= length) {
            raf.seek(end)
            val len = raf.readInt()
            if (len < MIN_CHUNK || len > MAX_CHUNK || end + 4 + len > length) break
            end += 4 + len
        }
        if (end != length) {
            val recovery = File(dir, "${f.name}.recovery-${System.currentTimeMillis()}")
            FileOutputStream(recovery).use { out ->
                raf.seek(end)
                val buf = ByteArray(8192)
                var left = length - end
                while (left > 0) {
                    val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n <= 0) break
                    out.write(buf, 0, n); left -= n
                }
                out.fd.sync()
            }
            raf.setLength(end)
            raf.fd.sync()
        }
        checkedEnds[f.name] = end
        return end
    }

    /** All events of the given months (all months if null), oldest first. Damaged chunks are skipped. */
    fun read(months: List<String>? = null): List<JournalEvent> = readReport(months).events

    /** Like [read], also counting chunks that could not be opened. */
    @Synchronized
    fun readReport(months: List<String>? = null): ReadResult {
        val out = ArrayList<JournalEvent>()
        var bad = 0
        for (m in months ?: months()) {
            bad += forEachPlainChunk(m) { chunk ->
                try { out += decode(chunk) } catch (e: Exception) { bad++ }
            }
        }
        out.sortWith(compareBy<JournalEvent> { it.seconds }.thenBy { it.seq })
        return ReadResult(out, bad)
    }

    /** The month as plain (decrypted) chunks, for a password-locked backup. Whole month in memory: use for one month only. */
    @Synchronized
    fun exportPlain(month: String): ByteArray {
        val b = ByteArrayOutputStream()
        val out = DataOutputStream(b)
        out.write(MAGIC); out.writeByte(VERSION.toInt())
        forEachPlainChunk(month) { out.writeInt(it.size); out.write(it) }
        return b.toByteArray()
    }

    /** Hands each plain chunk of a month to [emit] (for a backup, one chunk at a time); returns chunks that could not be opened. */
    @Synchronized
    fun exportChunks(month: String, emit: (ByteArray) -> Unit): Int = forEachPlainChunk(month, emit)

    /**
     * Adds events from a backup to a month, keeping every event already there (events in both are kept once).
     * The month is rewritten to a temporary file and swapped in only when complete.
     */
    @Synchronized
    fun mergeMonth(month: String, incoming: List<JournalEvent>) {
        require(MONTH.matches(month)) { "bad month name" }
        if (incoming.isEmpty()) return
        val existing = if (monthFile(month).exists()) readReport(listOf(month)).also {
            if (it.unreadableChunks > 0) throw IOException("month $month has chunks this phone cannot open; not touching it")
        }.events else emptyList()
        val seen = HashSet<String>()
        val merged = (existing + incoming).filter { seen.add(identity(it)) }.sortedWith(compareBy<JournalEvent> { it.seconds }.thenBy { it.seq })
        if (merged.size == existing.size) return
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("could not create the journal folder")
        val af = AtomicFile(monthFile(month))
        val out = af.startWrite()
        try {
            val d = DataOutputStream(out)
            d.write(MAGIC); d.writeByte(VERSION.toInt())
            for (part in merged.chunked(2000)) {
                val plain = ByteArrayOutputStream().also { b -> DataOutputStream(GZIPOutputStream(b)).use { JournalCodec.write(part, it) } }.toByteArray()
                val sealed = seal(plain)
                d.writeInt(sealed.size); d.write(sealed)
            }
            d.flush()
            af.finishWrite(out)
        } catch (e: Exception) {
            af.failWrite(out)
            throw e
        }
        checkedEnds.remove(monthFile(month).name)
    }

    fun sizeBytes(): Long = (dir.listFiles() ?: emptyArray()).sumOf { it.length() }

    /** Deletes every journal file. Returns false if any file could not be deleted. */
    @Synchronized
    fun deleteAll(): Boolean {
        checkedEnds.clear()
        var ok = true
        dir.listFiles()?.forEach { if (!it.delete() && it.exists()) ok = false }
        return ok
    }

    /** Calls [block] with each chunk that opens; returns how many chunks could not be opened. */
    private fun forEachPlainChunk(month: String, block: (ByteArray) -> Unit): Int {
        val f = monthFile(month)
        if (!f.exists()) return 0
        var bad = 0
        DataInputStream(f.inputStream().buffered()).use { input ->
            val magic = ByteArray(4)
            try { input.readFully(magic) } catch (e: EOFException) { return 0 }
            if (!magic.contentEquals(MAGIC)) return 1
            input.readByte()
            val key = key()
            val legacy: SecretKey? by lazy { legacyKey() }
            while (true) {
                val len = try { input.readInt() } catch (e: EOFException) { break }
                if (len < MIN_CHUNK || len > MAX_CHUNK) { bad++; break } // a cut-off tail (repaired on the next append)
                val sealed = ByteArray(len)
                try { input.readFully(sealed) } catch (e: EOFException) { bad++; break }
                val plain = open(key, sealed) ?: legacy?.let { open(it, sealed) }
                if (plain == null) bad++ else block(plain)
            }
        }
        return bad
    }

    private fun open(k: SecretKey, sealed: ByteArray): ByteArray? = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, sealed, 0, 12))
        cipher.doFinal(sealed, 12, sealed.size - 12)
    } catch (e: Exception) { null }

    companion object {
        private val MAGIC = byteArrayOf('P'.code.toByte(), 'S'.code.toByte(), 'K'.code.toByte(), 'J'.code.toByte())
        private const val VERSION: Byte = 1
        private const val MIN_CHUNK = 28 // IV + tag
        private const val MAX_CHUNK = 64 * 1024 * 1024
        const val EXT = ".pskj"
        val MONTH = Regex("\\d{4}-\\d{2}")

        fun monthOf(seconds: Long): String = YearMonth.from(Instant.ofEpochSecond(seconds).atZone(ZoneId.systemDefault())).toString()

        fun decode(plainChunk: ByteArray): List<JournalEvent> =
            DataInputStream(GZIPInputStream(ByteArrayInputStream(plainChunk))).use { JournalCodec.read(it) }

        /** Same event, wherever it came from (used to merge a backup into the phone's journal without doubles). */
        fun identity(e: JournalEvent): String = buildString {
            append(e.seconds).append('|').append(e.type).append('|').append(e.group).append('|').append(e.word).append('|')
            append(e.typed).append('|').append(e.method).append('|').append(e.context.joinToString("\u0001"))
        }

        /**
         * Reads a month exported by [exportPlain] (from a backup), checking every chunk. Throws if anything is malformed,
         * so a damaged backup changes nothing.
         */
        fun parsePlainMonth(data: ByteArray): List<JournalEvent> {
            val input = DataInputStream(ByteArrayInputStream(data))
            val magic = ByteArray(4).also { input.readFully(it) }
            if (!magic.contentEquals(MAGIC)) throw IOException("not a journal month")
            val v = input.readByte()
            if (v > VERSION) throw IOException("journal month from a newer version")
            val out = ArrayList<JournalEvent>()
            while (true) {
                val len = try { input.readInt() } catch (e: EOFException) { break }
                if (len < 1 || len > MAX_CHUNK) throw IOException("bad chunk length")
                val chunk = ByteArray(len).also { input.readFully(it) }
                out += decode(chunk)
            }
            return out
        }
    }
}
