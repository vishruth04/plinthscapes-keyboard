/*
 * Plinthscapes Keyboard - one shared personal memory, typing journal and nightly care for the keyboard process.
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * Saving (0.7.1): every journal event gets a running number. The memory file stores the number of the last event it
 * already includes, taken at the same moment as the memory itself. On start, exactly the events after that number
 * are learned again from the journal, so a crash never counts a word twice or loses it.
 * If the memory file cannot be opened, a copy is kept aside and the memory is rebuilt from the journal; if the
 * journal cannot be opened either (e.g. the phone's key is not available), learning stays off and nothing is
 * overwritten: it tries again later, and the owner can choose "Forget everything" to start fresh.
 */
package com.plinthscapes.keyboard.learning

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

object PlinthscapesLearning {
    private const val TAG = "PlinthscapesLearning"
    const val PREF_ENABLED = "plinthscapes_memory_enabled"
    const val DEFAULT_ENABLED = true
    const val PREF_JOURNAL_PAUSED = "plinthscapes_journal_paused"

    val memory = PersonalMemory()
    val stats = TypingStats()
    /** Where the user's thumbs land on the letter keys (see TapModel); plain numbers only, saved in taps.v1.txt. */
    val taps = TapModel()
    @Volatile private var savedTapChanges = 0L
    @Volatile var glideWeights = GlideWeights()
        private set
    /** Added to the autocorrect threshold: above 0 = more careful, below 0 = bolder. Tuned nightly from the undo rate. */
    @Volatile var autocorrectOffset = 0f
        private set

    /** Saving and loading: short jobs only, so the journal is written every 20 s. */
    private val io = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ps-memory").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    /** Nightly tuning and backups: long jobs, on their own thread. */
    private val nightly = Executors.newSingleThreadExecutor { r -> Thread(r, "ps-nightly").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    private val main by lazy { Handler(Looper.getMainLooper()) }

    @Volatile private var store: MemoryStore? = null
    @Volatile private var journalStore: JournalStore? = null
    @Volatile private var appContext: Context? = null
    @Volatile private var loaded = false
    @Volatile private var loading = false
    /** Forget-everything or restore is running: learning and recording wait. */
    @Volatile private var busy = false
    @Volatile private var loadFailedAt = 0L
    /** Why learning is off, for the settings screen (null when all is well). */
    @Volatile var problem: String? = null
        private set
    @Volatile private var pendingSave: ScheduledFuture<*>? = null
    @Volatile private var savedChangeCount = Long.MIN_VALUE
    @Volatile private var lastMemorySaveMillis = 0L
    /** Number of the last journal event handed out (guarded by [memory]'s lock). */
    private var lastSeq = 0L
    @Volatile private var reservedSeq = 0L
    private val pendingEvents = ArrayList<JournalEvent>()
    @Volatile var nightlyCancelled = false

    /** Ready to learn and suggest: the phone has been unlocked once and the memory file has been read. */
    val isReady: Boolean get() = loaded && !busy

    fun nowSeconds() = System.currentTimeMillis() / 1000

    private fun dir(context: Context) = File(context.filesDir, "plinthscapes")

    /** Call often; cheap after the first time. Does nothing until the phone has been unlocked once since restart. */
    @Synchronized
    fun ensureLoaded(context: Context) {
        if (loaded || loading) return
        if (loadFailedAt != 0L && System.currentTimeMillis() - loadFailedAt < RETRY_MILLIS) return
        if (!isUserUnlocked(context)) return
        loading = true
        val app = context.applicationContext ?: context
        appContext = app
        io.execute {
            try {
                load(app)
                loadFailedAt = 0L
                problem = null
                setFailingSince(app, 0L)
            } catch (e: Throwable) {
                Log.e(TAG, "learning is off: the saved memory could not be opened (files kept as they are)", e)
                synchronized(memory) { memory.clear(); pendingEvents.clear() }
                store = null; journalStore = null; loaded = false
                loadFailedAt = System.currentTimeMillis()
                if (failingSince(app) == 0L) setFailingSince(app, nowSeconds())
                problem = e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")
            } finally {
                synchronized(this) { loading = false }
            }
        }
    }

    private fun load(app: Context) {
        val d = dir(app)
        val s = MemoryStore(app)
        val j = JournalStore(app)
        var maxSeq = readSeqFile(d)
        var failure: Exception? = null
        val info: MemoryStore.Loaded? = try { s.load(memory) } catch (e: Exception) { failure = e; null }
        if (failure != null) {
            Log.w(TAG, "could not read the memory file; keeping a copy and rebuilding from the journal", failure)
            keepUnreadableCopy(s, d)
            memory.clear()
            // throws if the journal cannot be opened at all (e.g. the phone's key is not available): nothing is overwritten
            val r = j.readReport()
            if (r.events.isEmpty()) {
                // a damaged file with nothing to rebuild from: after a day of failing, start fresh (the copy stays kept)
                if (failingSince(app) == 0L || nowSeconds() - failingSince(app) < 24 * 3600)
                    throw IllegalStateException("the memory file could not be opened and the journal has nothing to rebuild it from", failure)
                NightlyLog.add(app, "Memory file could not be opened for a day; started fresh. A copy of the old file was kept.")
                memory.clear(); memory.markChanged()
                finishLoad(app, s, j, maxSeq, rebuilt = true)
                return
            }
            r.events.forEach { JournalReplay.apply(memory, it); if (it.seq > maxSeq) maxSeq = it.seq }
            memory.markChanged()
            NightlyLog.add(app, "Memory file could not be opened; rebuilt from the typing journal (${r.events.size} events). A copy of the old file was kept.")
            finishLoad(app, s, j, maxSeq, rebuilt = true)
            return
        }
        if (info == null) {
            // no memory file yet (or it was lost): everything is in the journal
            memory.clear()
            if (j.months().isNotEmpty()) {
                val r = j.readReport()
                if (r.events.isEmpty() && r.unreadableChunks > 0) throw IllegalStateException("journal could not be opened")
                r.events.forEach { JournalReplay.apply(memory, it); if (it.seq > maxSeq) maxSeq = it.seq }
                if (r.events.isNotEmpty()) { memory.markChanged(); Log.i(TAG, "built the memory from ${r.events.size} journal events") }
            }
            finishLoad(app, s, j, maxSeq, rebuilt = true)
            return
        }
        maxSeq = maxOf(maxSeq, info.cursor, replaySince(app, j, info))
        finishLoad(app, s, j, maxSeq, rebuilt = false)
    }

    /** Learns again the journal events the memory file does not include yet. Returns the highest event number seen. */
    private fun replaySince(app: Context, j: JournalStore, info: MemoryStore.Loaded): Long {
        val legacy = info.cursor < 0
        val mark = if (!legacy) info.savedSeconds else
            try { File(dir(app), MARK_FILE).takeIf { it.exists() }?.readText()?.trim()?.toLong() } catch (e: Exception) { null }
        val since = mark ?: 0L
        // months around the save, plus any month file written to since (covers clock changes)
        val months = if (legacy && mark == null) j.months().takeLast(2)
            else j.months().filter { it >= JournalStore.monthOf(since - 31L * 24 * 3600) || j.monthFile(it).lastModified() >= (since - 2L * 24 * 3600) * 1000 }
        val r = j.readReport(months)
        if (r.unreadableChunks > 0) Log.w(TAG, "${r.unreadableChunks} journal chunks could not be opened")
        val events = eventsToReplay(r.events, info.cursor, mark)
        events.forEach { JournalReplay.apply(memory, it) }
        if (events.isNotEmpty()) { memory.markChanged(); Log.i(TAG, "learned again ${events.size} journal events since the last memory save") }
        return r.events.maxOfOrNull { it.seq } ?: 0L
    }

    /**
     * The journal events a memory file does not include yet, in the order they happened, each once.
     * [cursor] >= 0: the file's own event number (0.7.1). [cursor] < 0: a 0.7.0 file with its saved time [legacyMark]
     * (or a 0.5 file without one, null): older unnumbered events by time, and every numbered (0.7.1) event.
     */
    fun eventsToReplay(events: List<JournalEvent>, cursor: Long, legacyMark: Long?): List<JournalEvent> {
        val take: (JournalEvent) -> Boolean = when {
            cursor >= 0 -> { e -> e.seq > cursor }
            legacyMark == null -> { e -> e.seq > 0 }
            else -> { e -> e.seq > 0 || e.seconds > legacyMark }
        }
        val seen = HashSet<Long>()
        return events.filter { take(it) && (it.seq == 0L || seen.add(it.seq)) }
            .sortedWith(compareBy<JournalEvent> { it.seq > 0 }.thenBy { it.seq }.thenBy { it.seconds })
    }

    private fun finishLoad(app: Context, s: MemoryStore, j: JournalStore, maxSeq: Long, rebuilt: Boolean) {
        loadTuning(app)
        try { stats.decode(File(dir(app), STATS_FILE).takeIf { it.exists() }?.readText()) } catch (e: Exception) { }
        try { taps.decode(File(dir(app), TAPS_FILE).takeIf { it.exists() }?.readText()); savedTapChanges = taps.changeCount } catch (e: Exception) { }
        synchronized(memory) { lastSeq = maxSeq }
        reservedSeq = maxSeq
        savedChangeCount = if (rebuilt || memory.changeCount > 0) Long.MIN_VALUE else memory.changeCount
        store = s
        journalStore = j
        loaded = true
        NightlyJob.schedule(app)
        if (!stats.hasDays()) io.execute { fillDayStats(j) }
    }

    /** After updating to 0.8: count the words per day from the journal's last three months, for the stats screen chart. */
    private fun fillDayStats(j: JournalStore) {
        try {
            val counts = HashMap<java.time.LocalDate, Long>()
            j.months().sorted().takeLast(3).forEach { m -> stats.countDays(j.read(listOf(m)), counts) }
            stats.mergeDays(counts)
        } catch (e: Exception) { Log.w(TAG, "could not count words per day from the journal", e) }
    }

    private fun failingSince(c: Context) = helium314.keyboard.latin.utils.DeviceProtectedUtils.getSharedPreferences(c).getLong(PREF_FAILING_SINCE, 0L)
    private fun setFailingSince(c: Context, v: Long) =
        helium314.keyboard.latin.utils.DeviceProtectedUtils.getSharedPreferences(c).edit().putLong(PREF_FAILING_SINCE, v).apply()

    private fun keepUnreadableCopy(s: MemoryStore, d: File) {
        try {
            val len = File(d, "memory.v1.enc").length()
            val already = d.listFiles()?.any { it.name.startsWith("memory.unreadable-") && it.length() == len } == true
            if (!already) s.preserveUnreadable()
        } catch (e: Exception) { Log.w(TAG, "could not keep a copy of the memory file", e) }
    }

    // ------------------------------------------------------------------ never-learn apps

    const val PREF_NEVER_LEARN_APPS = "plinthscapes_never_learn_apps"

    /** Banking/payment apps and the owner's own list: nothing is learned or recorded there. */
    fun isNeverLearnApp(packageName: String?): Boolean = !JournalPrivacy.mayRecord(packageName)

    fun setNeverLearnApps(text: String?) {
        JournalPrivacy.extraNeverRecord = (text ?: "").lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toSet()
    }

    // ------------------------------------------------------------------ journal

    fun journalPaused(context: Context?): Boolean =
        context?.let { helium314.keyboard.latin.utils.DeviceProtectedUtils.getSharedPreferences(it).getBoolean(PREF_JOURNAL_PAUSED, false) } ?: false

    /**
     * Record one event (already privacy-checked by the caller). Call it inside `synchronized(memory)` together with
     * the learning it describes, so a memory save never falls between the two.
     */
    fun record(event: JournalEvent) {
        if (!isReady || journalPaused(appContext)) return
        stats.record(event)
        synchronized(memory) {
            lastSeq++
            synchronized(pendingEvents) { pendingEvents += event.withSeq(lastSeq) }
        }
        scheduleSave()
    }

    // ------------------------------------------------------------------ saving

    /** Save soon (changes are grouped so the phone is not writing after every word). */
    fun scheduleSave() {
        if (!isReady || pendingSave?.isDone == false) return
        pendingSave = io.schedule({ saveNow(memoryToo = System.currentTimeMillis() - lastMemorySaveMillis > MEMORY_SAVE_MILLIS) }, 20, TimeUnit.SECONDS)
    }

    /** Save now in the background, e.g. when the keyboard closes; also tidies up and starts the nightly care when due. */
    fun flush() {
        if (!isReady) return
        io.execute {
            try { memory.pruneIfNeeded(nowSeconds()) } catch (e: Exception) { Log.w(TAG, "prune failed", e) }
            saveNow(memoryToo = true)
            maybeRunNightly()
        }
    }

    /** Runs on [io]. */
    private fun saveNow(memoryToo: Boolean = true) {
        if (!loaded) return
        val events = synchronized(pendingEvents) { ArrayList(pendingEvents).also { pendingEvents.clear() } }
        if (events.isNotEmpty() && !saveJournalBatch(events)) synchronized(pendingEvents) { pendingEvents.addAll(0, events) }
        if (memoryToo) saveMemory()
        saveTaps()
    }

    private fun saveTaps() {
        val ctx = appContext ?: return
        val changes = taps.changeCount
        if (changes == savedTapChanges) return
        try {
            val f = File(dir(ctx), TAPS_FILE)
            val tmp = File(dir(ctx), "$TAPS_FILE.tmp")
            tmp.writeText(taps.encode())
            if (!tmp.renameTo(f)) { f.writeText(taps.encode()); tmp.delete() }
            savedTapChanges = changes
        } catch (e: Exception) { Log.w(TAG, "could not save the tap model", e) }
    }

    /** Appends to the journal; the plain statistics are saved separately so their failure never repeats the batch. */
    private fun saveJournalBatch(events: List<JournalEvent>): Boolean {
        val j = journalStore ?: return false
        val ctx = appContext ?: return false
        try {
            val top = events.maxOf { it.seq }
            if (top > reservedSeq) { writeSeqFile(dir(ctx), top); reservedSeq = top }
            j.append(events)
        } catch (e: Exception) {
            Log.w(TAG, "could not save the journal (will try again)", e)
            return false
        }
        try { File(dir(ctx), STATS_FILE).writeText(stats.encode()) } catch (e: Exception) { Log.w(TAG, "journal saved, but not the statistics", e) }
        return true
    }

    /** Saves the memory if it changed. The snapshot and the event number it includes are taken together. */
    private fun saveMemory(): Boolean {
        val s = store ?: return false
        if (memory.changeCount == savedChangeCount) return true
        return try {
            var raw: ByteArray; var cursor: Long; var changes: Long
            synchronized(memory) { raw = memory.snapshotBytes(); cursor = lastSeq; changes = memory.changeCount }
            s.save(raw, cursor, nowSeconds())
            savedChangeCount = changes
            lastMemorySaveMillis = System.currentTimeMillis()
            appContext?.let { File(dir(it), MARK_FILE).delete() } // only used by files from 0.7.0
            true
        } catch (e: Exception) {
            Log.w(TAG, "could not save memory", e)
            false
        }
    }

    private fun readSeqFile(d: File): Long = try {
        AtomicFile(File(d, SEQ_FILE)).let { f -> if (f.baseFile.exists()) String(f.readFully()).trim().toLong() else 0L }
    } catch (e: Exception) { 0L }

    private fun writeSeqFile(d: File, value: Long) {
        if (!d.isDirectory) d.mkdirs()
        val f = AtomicFile(File(d, SEQ_FILE))
        val out = f.startWrite()
        try { out.write(value.toString().toByteArray()); f.finishWrite(out) } catch (e: Exception) { f.failWrite(out); throw e }
    }

    /** Runs [block] on the saving thread and waits for it (from a background thread only). */
    private fun <T> onIo(block: () -> T): T = io.submit(java.util.concurrent.Callable { block() }).get(10, TimeUnit.MINUTES)

    // ------------------------------------------------------------------ forget everything

    /**
     * Forget everything learned: the memory, the typing journal, statistics, tuning and any kept copies of unreadable
     * files. Backup files already saved elsewhere (the backup folder, the mini PC) are not touched.
     * [done] runs on the main thread with true if every file was deleted.
     */
    fun clearAll(context: Context, done: (Boolean) -> Unit = {}) {
        val app = context.applicationContext ?: context
        appContext = app
        busy = true
        io.execute {
            var ok = true
            try {
                synchronized(memory) {
                    memory.clear()
                    synchronized(pendingEvents) { pendingEvents.clear() }
                    lastSeq = 0
                }
                reservedSeq = 0
                memory.params = RankingParams()
                glideWeights = GlideWeights()
                autocorrectOffset = 0f
                stats.decode(null)
                taps.clear()
                savedTapChanges = taps.changeCount
                try { if (!(journalStore ?: JournalStore(app)).deleteAll()) ok = false } catch (e: Exception) { ok = false }
                (store ?: MemoryStore(app)).delete()
                dir(app).listFiles()?.forEach { f ->
                    if (f.isFile && f.name != "datakey.v1" && !f.name.startsWith("datakey.unusable") && !f.delete() && f.exists()) ok = false
                }
                // everything locked with the data key is gone now: if that key cannot be opened, put it aside for a new one
                if (!MemoryStore.dataKeyWorks(dir(app))) {
                    File(dir(app), "datakey.v1").renameTo(File(dir(app), "datakey.unusable-${System.currentTimeMillis()}"))
                }
                savedChangeCount = memory.changeCount
                loadFailedAt = 0L
                setFailingSince(app, 0L)
                problem = null
                NightlyLog.add(app, if (ok) "Everything learned was forgotten" else "Forget everything: some files could not be deleted")
            } catch (e: Exception) {
                Log.w(TAG, "forget everything failed", e)
                ok = false
            } finally {
                busy = false
            }
            if (!loaded) ensureLoaded(app)
            main.post { done(ok) }
        }
    }

    fun journal(): JournalStore? = journalStore

    // ------------------------------------------------------------------ backup and restore (settings screen and nightly)

    /**
     * Writes a password-locked backup of everything to [out] (version 3, written piece by piece).
     * Pending journal events are saved first. Runs on the calling (background) thread.
     */
    fun writeBackup(context: Context, out: OutputStream, password: CharArray, snippets: String, cancellable: Boolean = false) {
        check(loaded) { "learning is not ready" }
        onIo { saveNow(memoryToo = false) }
        val raw = synchronized(memory) { memory.snapshotBytes() }
        val j = journalStore ?: JournalStore(context)
        var unreadable = 0
        PlinthscapesBackup.writeStream(raw, snippets, password, out) { w ->
            for (m in j.months()) {
                if (cancellable) checkCancelled()
                w.writeMonth(m) { emit -> unreadable += j.exportChunks(m, emit) }
            }
        }
        if (unreadable > 0) NightlyLog.add(context, "Backup: $unreadable journal pieces could not be opened and were left out")
    }

    /** Manual backup from settings: everything in the background; [done] on the main thread with the error or null. */
    fun backupAsync(context: Context, open: () -> OutputStream, password: CharArray, snippets: String, done: (Throwable?) -> Unit) {
        val app = context.applicationContext ?: context
        nightly.execute {
            val err = try { open().use { writeBackup(app, it, password, snippets) }; null } catch (e: Throwable) { e } finally { password.fill(' ') }
            main.post { done(err) }
        }
    }

    class RestoreResult(val snippets: String?, val months: Int)

    /**
     * Restores a backup: journal months are merged into the phone's journal (nothing already on the phone is lost),
     * and the memory is replaced by the backup's memory only once the whole file has been read and checked; then
     * whatever was typed after the backup was made is learned again on top. Runs in the background; [done] gets
     * the result or the error on the main thread. Learning pauses meanwhile.
     */
    fun restoreAsync(context: Context, open: () -> InputStream, password: CharArray, done: (RestoreResult?, Throwable?) -> Unit) {
        val app = context.applicationContext ?: context
        nightly.execute {
            var result: RestoreResult? = null
            val err = try {
                check(loaded) { "learning is not ready" }
                busy = true
                onIo { saveNow(memoryToo = false) }
                val j = journalStore ?: JournalStore(app)
                var memRaw: ByteArray? = null
                var snippets: String? = null
                var months = 0
                open().use { input ->
                    PlinthscapesBackup.readStream(input, password, object : PlinthscapesBackup.Receiver {
                        override fun memory(raw: ByteArray) { memRaw = raw }
                        override fun snippets(text: String) { snippets = text }
                        override fun month(month: String, events: List<JournalEvent>) {
                            // backup events lose their numbers: they belong to another install's count
                            onIo { j.mergeMonth(month, events.map { it.withSeq(0) }) }
                            months++
                        }
                    })
                }
                val raw = memRaw ?: throw java.io.IOException("backup has no memory")
                onIo {
                    synchronized(memory) {
                        java.io.DataInputStream(java.io.ByteArrayInputStream(raw)).use { memory.readFrom(it) }
                        // learn again what the journal has after the backup's memory was made (e.g. typing since then)
                        val after = memory.latestSeconds()
                        val newer = j.read(j.months().filter { it >= JournalStore.monthOf(after) }).filter { it.seconds > after }
                        newer.forEach { JournalReplay.apply(memory, it) }
                        memory.markChanged()
                    }
                    savedChangeCount = Long.MIN_VALUE
                    if (!saveMemory()) throw java.io.IOException("the restored memory could not be saved")
                }
                result = RestoreResult(snippets, months)
                NightlyLog.add(app, "Backup restored ($months months of journal merged)")
                null
            } catch (e: Throwable) {
                Log.w(TAG, "restore failed", e)
                e
            } finally {
                password.fill(' ')
                busy = false
            }
            main.post { done(result, err) }
        }
    }

    // ------------------------------------------------------------------ nightly care: tuning and backup

    private fun tuningFile(context: Context) = File(dir(context), TUNING_FILE)
    private fun historyFile(context: Context) = File(dir(context), HISTORY_FILE)

    /** The settings in use before a change, and when that change was made. */
    class TuningState(val adoptedAt: Long, val ranking: RankingParams, val glide: GlideWeights, val autocorrect: Float) {
        fun encode() = "$adoptedAt|${ranking.encode()}|${glide.encode()}|$autocorrect"
        companion object {
            fun decode(s: String): TuningState? = try {
                val p = s.split('|')
                TuningState(p[0].toLong(), RankingParams.decode(p[1])!!, GlideWeights.decode(p[2])!!, p[3].toFloat())
            } catch (e: Exception) { null }
        }
    }

    /**
     * Tuning file: line 1 = current ranking, line 2 = glide weights (older versions also listed earlier rankings
     * after that; they are moved to the history file). The autocorrect offset is kept in its own small file.
     */
    private fun loadTuning(context: Context) {
        try {
            val lines = tuningFile(context).takeIf { it.exists() }?.readLines() ?: emptyList()
            RankingParams.decode(lines.getOrNull(0))?.let { memory.params = it }
            GlideWeights.decode(lines.getOrNull(1))?.let { glideWeights = it }
            File(dir(context), AUTOCORRECT_FILE).takeIf { it.exists() }?.readText()?.trim()?.toFloatOrNull()?.let { autocorrectOffset = it }
            if (lines.size > 2 && !historyFile(context).exists()) {
                val week = nowSeconds() - 7L * 24 * 3600
                val old = lines.drop(2).mapNotNull { RankingParams.decode(it) }.map { TuningState(week, it, glideWeights, autocorrectOffset) }
                saveTuning(context, memory.params, glideWeights, old)
            }
        } catch (e: Exception) { }
    }

    fun tuningHistory(context: Context): List<TuningState> = try {
        historyFile(context).takeIf { it.exists() }?.readLines()?.mapNotNull { TuningState.decode(it) } ?: emptyList()
    } catch (e: Exception) { emptyList() }

    private fun saveTuning(context: Context, ranking: RankingParams, glide: GlideWeights, history: List<TuningState>) {
        dir(context).mkdirs()
        tuningFile(context).writeText(listOf(ranking.encode(), glide.encode()).joinToString("\n"))
        historyFile(context).writeText(history.take(10).joinToString("\n") { it.encode() })
        File(dir(context), AUTOCORRECT_FILE).writeText(autocorrectOffset.toString())
    }

    /** Go back to the settings used before the last change: ranking, swipe weights and autocorrect (from My typing). */
    fun undoLastTuning(context: Context): Boolean {
        val history = tuningHistory(context)
        val prev = history.firstOrNull() ?: return false
        memory.params = prev.ranking
        glideWeights = prev.glide
        autocorrectOffset = prev.autocorrect
        saveTuning(context, prev.ranking, prev.glide, history.drop(1))
        NightlyLog.add(context, "Settings put back by hand to the previous version")
        return true
    }

    private fun isCharging(context: Context): Boolean {
        val i: Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    }

    /** Starts the nightly care when due: once a day after a success, or 2 hours after a failed try. */
    private fun maybeRunNightly(fromJob: Boolean = false, done: (() -> Unit)? = null) {
        val ctx = appContext ?: run { done?.invoke(); return }
        val prefs = helium314.keyboard.latin.utils.DeviceProtectedUtils.getSharedPreferences(ctx)
        val now = nowSeconds()
        val lastOk = prefs.getLong(PREF_LAST_NIGHTLY, 0L)
        val lastTry = prefs.getLong(PREF_LAST_NIGHTLY_TRY, 0L)
        if (now - lastOk < 20 * 3600 || now - lastTry < 2 * 3600 || (!fromJob && !isCharging(ctx))) { done?.invoke(); return }
        prefs.edit().putLong(PREF_LAST_NIGHTLY_TRY, now).apply()
        nightlyCancelled = false
        nightly.execute {
            try { if (runNightly(ctx)) prefs.edit().putLong(PREF_LAST_NIGHTLY, nowSeconds()).apply() } finally { done?.invoke() }
        }
    }

    private fun checkCancelled() { if (nightlyCancelled) throw java.util.concurrent.CancellationException("stopped by the phone") }

    /** Self-tuning (with rollback) and the nightly backup. Runs on the nightly thread. Returns true if all went well. */
    fun runNightly(ctx: Context): Boolean {
        var ok = true
        try {
            val now = nowSeconds()
            val j = journalStore ?: return false
            // only the recent months are read: tuning needs about 90 days, and the forever journal stays on disk
            val from = JournalStore.monthOf(now - TUNE_DAYS * 24 * 3600)
            val events = j.read(j.months().filter { it >= from }).filter { it.seconds >= now - TUNE_DAYS * 24 * 3600 }
            checkCancelled()
            val history = tuningHistory(ctx)
            var ranking = memory.params
            var glide = glideWeights
            var newHistory = history
            val last = history.firstOrNull()
            val before = TuningState(now, ranking, glide, autocorrectOffset)
            when {
                last != null && now - last.adoptedAt >= 2L * 24 * 3600 && SelfTuner.shouldRollBack(events, ranking, last.ranking, last.adoptedAt) -> {
                    ranking = last.ranking; glide = last.glide; newHistory = history.drop(1)
                    NightlyLog.add(ctx, "Rolled back: the last change did worse on what was typed since it was made")
                }
                last != null && now - last.adoptedAt < 7L * 24 * 3600 ->
                    NightlyLog.add(ctx, "Waiting: the last change is less than a week old")
                else -> {
                    val r = SelfTuner.tuneRanking(events, ranking, now)
                    NightlyLog.add(ctx, r.message)
                    checkCancelled()
                    val g = SelfTuner.tuneGlide(events, glide, now)
                    NightlyLog.add(ctx, g.message)
                    if (r.adopted) ranking = r.chosen
                    if (g.adopted) glide = g.chosen
                    if (r.adopted || g.adopted) newHistory = listOf(before) + history
                }
            }
            checkCancelled()
            val a = SelfTuner.tuneAutocorrect(events, autocorrectOffset, now)
            NightlyLog.add(ctx, a.second)
            autocorrectOffset = a.first
            memory.params = ranking
            glideWeights = glide
            saveTuning(ctx, ranking, glide, newHistory)
        } catch (e: java.util.concurrent.CancellationException) {
            NightlyLog.add(ctx, "Nightly care stopped by the phone; will try again")
            return false
        } catch (e: Throwable) {
            Log.w(TAG, "nightly tuning failed", e)
            NightlyLog.add(ctx, "Tuning failed: ${e.javaClass.simpleName}")
            ok = false
        }
        try {
            checkCancelled()
            NightlyBackup.run(ctx)?.let { NightlyLog.add(ctx, it); if (it.startsWith("Backup failed")) ok = false }
        } catch (e: java.util.concurrent.CancellationException) {
            NightlyLog.add(ctx, "Backup stopped by the phone; will try again")
            return false
        } catch (e: Throwable) {
            Log.w(TAG, "nightly backup failed", e)
            NightlyLog.add(ctx, "Backup failed: ${e.javaClass.simpleName}")
            ok = false
        }
        return ok
    }

    /** Called by [NightlyJob] when the phone is charging and idle. [done] is called when the work is over. */
    fun runFromJob(context: Context, done: () -> Unit) {
        ensureLoaded(context)
        nightly.execute {
            try {
                onIo { } // waits for loading (queued on the same thread) to finish
                if (!loaded) { done(); return@execute }
                onIo { memory.pruneIfNeeded(nowSeconds()); saveNow(memoryToo = true) }
                maybeRunNightlyNow(done)
            } catch (e: Throwable) { Log.w(TAG, "nightly job failed", e); done() }
        }
    }

    private fun maybeRunNightlyNow(done: () -> Unit) {
        // already on the nightly thread: run in place instead of queueing behind ourselves
        val ctx = appContext ?: run { done(); return }
        val prefs = helium314.keyboard.latin.utils.DeviceProtectedUtils.getSharedPreferences(ctx)
        val now = nowSeconds()
        if (now - prefs.getLong(PREF_LAST_NIGHTLY, 0L) < 20 * 3600 || now - prefs.getLong(PREF_LAST_NIGHTLY_TRY, 0L) < 2 * 3600) { done(); return }
        prefs.edit().putLong(PREF_LAST_NIGHTLY_TRY, now).apply()
        nightlyCancelled = false
        try { if (runNightly(ctx)) prefs.edit().putLong(PREF_LAST_NIGHTLY, nowSeconds()).apply() } finally { done() }
    }

    /** Run the nightly care now (from settings), in the background. */
    fun runNightlyNow(context: Context, done: () -> Unit) {
        val app = context.applicationContext ?: context
        nightlyCancelled = false
        nightly.execute {
            try {
                if (loaded) onIo { saveNow(memoryToo = true) }
                val prefs = helium314.keyboard.latin.utils.DeviceProtectedUtils.getSharedPreferences(app)
                if (runNightly(app)) prefs.edit().putLong(PREF_LAST_NIGHTLY, nowSeconds()).apply()
            } catch (e: Throwable) { Log.w(TAG, "nightly failed", e) } finally { done() }
        }
    }

    private fun isUserUnlocked(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return true
        val um = context.getSystemService(UserManager::class.java) ?: return true
        return um.isUserUnlocked
    }

    private const val STATS_FILE = "stats.v1.txt"
    private const val TAPS_FILE = "taps.v1.txt"
    private const val TUNING_FILE = "tuning.v1.txt"
    private const val HISTORY_FILE = "tuning-history.v2.txt"
    private const val MARK_FILE = "memory.mark.txt"
    private const val SEQ_FILE = "journal.seq.txt"
    private const val AUTOCORRECT_FILE = "autocorrect.v1.txt"
    private const val MEMORY_SAVE_MILLIS = 15 * 60 * 1000L
    private const val RETRY_MILLIS = 5 * 60 * 1000L
    private const val TUNE_DAYS = 90L
    private const val PREF_LAST_NIGHTLY = "plinthscapes_last_nightly"
    private const val PREF_LAST_NIGHTLY_TRY = "plinthscapes_last_nightly_try"
    private const val PREF_FAILING_SINCE = "plinthscapes_load_failing_since"
}

/** A short log of the nightly care, shown in My typing. */
object NightlyLog {
    private const val PREF = "plinthscapes_nightly_log"
    fun add(context: Context, line: String) {
        val prefs = helium314.keyboard.latin.utils.DeviceProtectedUtils.getSharedPreferences(context)
        val stamp = java.time.LocalDateTime.now().withNano(0).withSecond(0).toString().replace('T', ' ')
        synchronized(this) {
            val lines = (listOf("$stamp  $line") + (prefs.getString(PREF, "") ?: "").lines().filter { it.isNotBlank() }).take(30)
            prefs.edit().putString(PREF, lines.joinToString("\n")).apply()
        }
    }
    fun read(context: Context): List<String> =
        (helium314.keyboard.latin.utils.DeviceProtectedUtils.getSharedPreferences(context).getString(PREF, "") ?: "").lines().filter { it.isNotBlank() }
}
