/*
 * Plinthscapes Keyboard - the typing journal: a permanent, replayable history of what was typed.
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * Pure Kotlin. Each event is one committed word (with the words before it, what was typed, how it was entered
 * and the suggestions that were on offer), an undone autocorrection, or a word deleted right after typing.
 * The running memory (PersonalMemory) can be rebuilt from the journal at any time, and SelfTuner replays it to
 * test new ranking settings. Stored encrypted by JournalStore in monthly files; never deleted automatically.
 * Privacy: events are only made where the keyboard may learn (not passwords, email/web addresses, incognito,
 * apps that ask not to learn, banking apps), and long digit runs are masked before anything is kept.
 */
package com.plinthscapes.keyboard.learning

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/** A suggestion that was on offer. For swipes, the parts of its swipe score are kept so the weights can be re-tuned. */
class JournalCandidate(
    val word: String,
    val base: Double,
    val shape: Float = 0f, val location: Float = 0f, val freq: Float = 0f, val ends: Float = 0f, val prior: Float = 0f,
)

class JournalEvent(
    val seconds: Long,
    val type: Int,
    val group: Int,
    /** Up to three previous words, nearest first. */
    val context: List<String>,
    val word: String,
    /** The letters typed (for UNDO: the typed word that was autocorrected). */
    val typed: String,
    val method: Int = METHOD_TYPED,
    val startOfSentence: Boolean = false,
    /** Index of [word] among [candidates], or -1. */
    val chosenIndex: Int = -1,
    val candidates: List<JournalCandidate> = emptyList(),
    /**
     * Running number of the event (from 0.7.1; 0 in older events). The memory file stores the last number it
     * already includes, so after a crash exactly the later events are learned again, never twice, never skipped.
     */
    val seq: Long = 0,
) {
    fun withSeq(n: Long) = JournalEvent(seconds, type, group, context, word, typed, method, startOfSentence, chosenIndex, candidates, n)

    companion object {
        const val COMMIT = 1
        const val UNDO = 2
        const val DELETE = 3
        /** The user chose "stop suggesting this word" (word) or took that back (UNBLOCK). */
        const val BLOCK = 4
        const val UNBLOCK = 5

        const val METHOD_TYPED = 0
        const val METHOD_PICKED = 1
        const val METHOD_AUTOCORRECTED = 2
        const val METHOD_SWIPED = 3
    }
}

object JournalCodec {
    /** 2 = with the running number (0.7.1). */
    private const val EVENT_VERSION = 2

    fun write(events: List<JournalEvent>, out: DataOutputStream) {
        out.writeByte(EVENT_VERSION)
        out.writeInt(events.size)
        for (e in events) {
            out.writeLong(e.seq)
            out.writeLong(e.seconds); out.writeByte(e.type); out.writeByte(e.group)
            out.writeByte(e.context.size); e.context.forEach { out.writeUTF(it) }
            out.writeUTF(e.word); out.writeUTF(e.typed); out.writeByte(e.method); out.writeBoolean(e.startOfSentence)
            out.writeShort(e.chosenIndex)
            out.writeByte(e.candidates.size)
            for (c in e.candidates) {
                out.writeUTF(c.word); out.writeDouble(c.base)
                out.writeFloat(c.shape); out.writeFloat(c.location); out.writeFloat(c.freq); out.writeFloat(c.ends); out.writeFloat(c.prior)
            }
        }
    }

    fun read(input: DataInputStream): List<JournalEvent> {
        val v = input.readByte().toInt()
        if (v < 1 || v > EVENT_VERSION) throw IOException("journal events from an unknown version ($v)")
        val n = input.readInt()
        if (n < 0 || n > 1_000_000) throw IOException("bad journal event count")
        val out = ArrayList<JournalEvent>(n)
        repeat(n) {
            val seq = if (v >= 2) input.readLong() else 0L
            val seconds = input.readLong(); val type = input.readByte().toInt(); val group = input.readByte().toInt()
            val nContext = input.readByte().toInt()
            if (nContext !in 0..3) throw IOException("bad journal event")
            val context = List(nContext) { input.readUTF() }
            val word = input.readUTF(); val typed = input.readUTF(); val method = input.readByte().toInt()
            val sos = input.readBoolean(); val chosen = input.readShort().toInt()
            val nCands = input.readByte().toInt()
            if (nCands !in 0..32) throw IOException("bad journal event")
            val cands = List(nCands) {
                JournalCandidate(input.readUTF(), input.readDouble(), input.readFloat(), input.readFloat(), input.readFloat(), input.readFloat(), input.readFloat())
            }
            out += JournalEvent(seconds, type, group, context, word, typed, method, sos, chosen, cands, seq)
        }
        return out
    }
}

object JournalPrivacy {
    /** Banking, payment and trading apps: never journaled, even in normal text fields. */
    val neverRecord = setOf(
        "com.sbi.lotusintouch", "com.sbi.SBIFreedomPlus", "com.csam.icici.bank.imobile", "com.snapwork.hdfc",
        "com.hdfcbank.payzapp", "com.axis.mobile", "com.msf.kbank.mobile", "com.kotak.mobile.banking",
        "com.infrasofttech.indianBank", "com.iob.mobilebanking", "com.canarabank.mobility", "com.bankofbaroda.mconnect",
        "com.indusind.mobile", "com.fedmobile", "com.yesbank", "net.one97.paytm", "com.phonepe.app",
        "com.google.android.apps.nbu.paisa.user", "in.org.npci.upiapp", "in.amazon.mShop.android.shopping.pay",
        "com.zerodha.kite3", "com.nextbillion.groww", "com.dreamplug.androidapp", "com.mobikwik_new",
    )

    private val digits = Regex("\\p{Nd}{4,}")
    /** Numbers written in groups, e.g. "12-34-56-78" or "98 765 43210": 6+ digits in all. */
    private val groupedDigits = Regex("\\p{Nd}(?:[ \\-]?\\p{Nd}){5,}")
    private val handles = Regex("[\\w.+-]+@[\\w.-]+")

    /**
     * Long digit runs (phone, account, card, Aadhaar numbers, OTPs), also when written in groups, become "#";
     * emails and UPI IDs become "@". A heuristic, not a guarantee: the never-learn app list is the main protection.
     */
    fun mask(text: String): String = digits.replace(groupedDigits.replace(handles.replace(text, "@"), "#"), "#")

    /** Apps the owner added in settings (one package name per line), on top of [neverRecord]. */
    @Volatile var extraNeverRecord: Set<String> = emptySet()

    fun mayRecord(packageName: String?): Boolean = packageName == null || (packageName !in neverRecord && packageName !in extraNeverRecord)
}

/** Rebuilds a memory from journal events (used after a damaged memory file, and by SelfTuner). */
object JournalReplay {
    fun apply(memory: PersonalMemory, e: JournalEvent) {
        val group = AppGroup.entries.getOrElse(e.group) { AppGroup.OTHER }
        when (e.type) {
            JournalEvent.COMMIT -> {
                memory.learnWord(e.word, e.context.getOrNull(0), e.context.getOrNull(1), group, e.startOfSentence, e.seconds, e.context.getOrNull(2))
                if (e.method == JournalEvent.METHOD_PICKED) memory.onPicked(e.word, e.seconds)
            }
            JournalEvent.UNDO -> memory.onCorrectionUndone(e.typed, e.word, e.seconds)
            JournalEvent.DELETE -> memory.onWordDeleted(e.word, e.seconds)
            JournalEvent.BLOCK -> memory.setBlocked(e.word, true)
            JournalEvent.UNBLOCK -> memory.setBlocked(e.word, false)
        }
    }
}
