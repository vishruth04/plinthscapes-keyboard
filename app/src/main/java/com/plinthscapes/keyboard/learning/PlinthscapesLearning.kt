/*
 * Plinthscapes Keyboard - one shared personal memory, typing journal and nightly care for the keyboard process.
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.plinthscapes.keyboard.learning

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.UserManager
import android.util.Log
import java.io.File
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
    @Volatile var glideWeights = GlideWeights()
        private set

    private val io = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ps-memory").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    @Volatile private var store: MemoryStore? = null
    @Volatile private var journalStore: JournalStore? = null
    @Volatile private var appContext: Context? = null
    @Volatile private var loaded = false
    @Volatile private var loading = false
    @Volatile private var pendingSave: ScheduledFuture<*>? = null
    @Volatile private var savedChangeCount = 0L
    private val pendingEvents = ArrayList<JournalEvent>()

    /** Ready to learn and suggest: the phone has been unlocked once and the memory file has been read. */
    val isReady: Boolean get() = loaded

    fun nowSeconds() = System.currentTimeMillis() / 1000

    private fun dir(context: Context) = File(context.filesDir, "plinthscapes")

    /** Call often; cheap after the first time. Does nothing until the phone has been unlocked once since restart. */
    fun ensureLoaded(context: Context) {
        if (loaded || loading) return
        if (!isUserUnlocked(context)) return
        loading = true
        val app = context.applicationContext ?: context
        appContext = app
        io.execute {
            try {
                val s = MemoryStore(app)
                val j = JournalStore(app)
                journalStore = j
                try {
                    s.load(memory)
                } catch (e: Exception) {
                    // A damaged or unreadable memory file must never stop typing: rebuild it from the journal.
                    Log.w(TAG, "could not read memory, rebuilding from the journal", e)
                    memory.clear()
                    try { j.read().forEach { JournalReplay.apply(memory, it) }; memory.markChanged() } catch (e2: Exception) { Log.w(TAG, "journal rebuild failed", e2) }
                }
                loadTuning(app)
                try { stats.decode(File(dir(app), STATS_FILE).takeIf { it.exists() }?.readText()) } catch (e: Exception) { }
                savedChangeCount = if (memory.changeCount > 0) -1 else memory.changeCount
                store = s
                loaded = true
            } finally {
                loading = false
            }
        }
    }

    // ------------------------------------------------------------------ journal

    fun journalPaused(context: Context?): Boolean =
        context?.let { helium314.keyboard.latin.utils.DeviceProtectedUtils.getSharedPreferences(it).getBoolean(PREF_JOURNAL_PAUSED, false) } ?: false

    /** Record one event (already privacy-checked by the caller). */
    fun record(event: JournalEvent) {
        if (!loaded || journalPaused(appContext)) return
        stats.record(event)
        synchronized(pendingEvents) { pendingEvents += event }
        scheduleSave()
    }

    // ------------------------------------------------------------------ saving

    /** Save soon (changes are grouped so the phone is not writing after every word). */
    fun scheduleSave() {
        if (!loaded || pendingSave?.isDone == false) return
        pendingSave = io.schedule({ saveNow() }, 20, TimeUnit.SECONDS)
    }

    /** Save now in the background, e.g. when the keyboard closes; also starts the nightly care when it is due. */
    fun flush() {
        if (!loaded) return
        io.execute { saveNow(); maybeRunNightly() }
    }

    private fun saveNow() {
        val events = synchronized(pendingEvents) { ArrayList(pendingEvents).also { pendingEvents.clear() } }
        if (events.isNotEmpty()) {
            try {
                journalStore?.append(events)
                appContext?.let { File(dir(it), STATS_FILE).writeText(stats.encode()) }
            } catch (e: Exception) {
                Log.w(TAG, "could not save journal", e)
                synchronized(pendingEvents) { pendingEvents.addAll(0, events) }
            }
        }
        val s = store ?: return
        val changes = memory.changeCount
        if (changes == savedChangeCount) return
        try {
            s.save(memory)
            savedChangeCount = changes
        } catch (e: Exception) {
            Log.w(TAG, "could not save memory", e)
        }
    }

    /** Save now whatever the memory holds (after a restore). */
    fun forceSave() {
        if (!loaded) return
        io.execute {
            try { store?.save(memory); savedChangeCount = memory.changeCount } catch (e: Exception) { Log.w(TAG, "could not save memory", e) }
        }
    }

    /** Forget everything learned, on the phone and in the saved files (journal included). */
    fun clearAll(context: Context) {
        memory.clear()
        synchronized(pendingEvents) { pendingEvents.clear() }
        val app = context.applicationContext ?: context
        io.execute {
            try { (store ?: MemoryStore(app)).delete() } catch (e: Exception) { Log.w(TAG, "could not delete memory file", e) }
            try { (journalStore ?: JournalStore(app)).deleteAll() } catch (e: Exception) { }
            File(dir(app), STATS_FILE).delete()
            stats.decode(null)
            savedChangeCount = memory.changeCount
        }
    }

    fun journal(): JournalStore? = journalStore

    // ------------------------------------------------------------------ nightly care: tuning and backup

    private fun tuningFile(context: Context) = File(dir(context), TUNING_FILE)

    /** Tuning file: line 1 = current ranking, line 2 = glide weights, then up to 10 earlier rankings, newest first. */
    private fun loadTuning(context: Context) {
        try {
            val lines = tuningFile(context).takeIf { it.exists() }?.readLines() ?: return
            RankingParams.decode(lines.getOrNull(0))?.let { memory.params = it }
            GlideWeights.decode(lines.getOrNull(1))?.let { glideWeights = it }
        } catch (e: Exception) { }
    }

    fun previousRankings(context: Context): List<RankingParams> = try {
        tuningFile(context).takeIf { it.exists() }?.readLines()?.drop(2)?.mapNotNull { RankingParams.decode(it) } ?: emptyList()
    } catch (e: Exception) { emptyList() }

    private fun saveTuning(context: Context, ranking: RankingParams, glide: GlideWeights, history: List<RankingParams>) {
        dir(context).mkdirs()
        tuningFile(context).writeText((listOf(ranking.encode(), glide.encode()) + history.take(10).map { it.encode() }).joinToString("\n"))
    }

    /** Go back to the ranking used before the last change (from My typing). */
    fun undoLastTuning(context: Context): Boolean {
        val history = previousRankings(context)
        val prev = history.firstOrNull() ?: return false
        memory.params = prev
        saveTuning(context, prev, glideWeights, history.drop(1))
        NightlyLog.add(context, "Settings put back by hand to the previous version")
        return true
    }

    private fun isCharging(context: Context): Boolean {
        val i: Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    }

    private fun maybeRunNightly() {
        val ctx = appContext ?: return
        val prefs = helium314.keyboard.latin.utils.DeviceProtectedUtils.getSharedPreferences(ctx)
        val last = prefs.getLong(PREF_LAST_NIGHTLY, 0L)
        if (nowSeconds() - last < 20 * 3600 || !isCharging(ctx)) return
        prefs.edit().putLong(PREF_LAST_NIGHTLY, nowSeconds()).apply()
        runNightly(ctx)
    }

    /** Self-tuning (with rollback) and the nightly backup. Runs on the background thread. */
    fun runNightly(ctx: Context) {
        try {
            val now = nowSeconds()
            val j = journalStore ?: return
            val events = j.read()
            val history = previousRankings(ctx)
            var ranking = memory.params
            var glide = glideWeights
            var newHistory = history
            val prev = history.firstOrNull()
            if (prev != null && SelfTuner.shouldRollBack(events, ranking, prev, now)) {
                ranking = prev; newHistory = history.drop(1)
                NightlyLog.add(ctx, "Rolled back: the last change did worse on the last 7 days")
            } else {
                val r = SelfTuner.tuneRanking(events, ranking, now)
                NightlyLog.add(ctx, r.message)
                if (r.adopted) { newHistory = listOf(ranking) + history; ranking = r.chosen }
                val g = SelfTuner.tuneGlide(events, glide, now)
                NightlyLog.add(ctx, g.message)
                if (g.adopted) glide = g.chosen
            }
            memory.params = ranking
            glideWeights = glide
            saveTuning(ctx, ranking, glide, newHistory)
        } catch (e: Throwable) {
            Log.w(TAG, "nightly tuning failed", e)
            NightlyLog.add(ctx, "Tuning failed: ${e.javaClass.simpleName}")
        }
        try {
            saveNow()
            NightlyBackup.run(ctx)?.let { NightlyLog.add(ctx, it) }
        } catch (e: Throwable) {
            Log.w(TAG, "nightly backup failed", e)
            NightlyLog.add(ctx, "Backup failed: ${e.javaClass.simpleName}")
        }
    }

    /** Run the nightly care now (from settings), on the background thread. */
    fun runNightlyNow(context: Context, done: () -> Unit) {
        val app = context.applicationContext ?: context
        io.execute { runNightly(app); done() }
    }

    private fun isUserUnlocked(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return true
        val um = context.getSystemService(UserManager::class.java) ?: return true
        return um.isUserUnlocked
    }

    private const val STATS_FILE = "stats.v1.txt"
    private const val TUNING_FILE = "tuning.v1.txt"
    private const val PREF_LAST_NIGHTLY = "plinthscapes_last_nightly"
}

/** A short log of the nightly care, shown in My typing. */
object NightlyLog {
    private const val PREF = "plinthscapes_nightly_log"
    fun add(context: Context, line: String) {
        val prefs = helium314.keyboard.latin.utils.DeviceProtectedUtils.getSharedPreferences(context)
        val stamp = java.time.LocalDateTime.now().withNano(0).withSecond(0).toString().replace('T', ' ')
        val lines = (listOf("$stamp  $line") + (prefs.getString(PREF, "") ?: "").lines().filter { it.isNotBlank() }).take(30)
        prefs.edit().putString(PREF, lines.joinToString("\n")).apply()
    }
    fun read(context: Context): List<String> =
        (helium314.keyboard.latin.utils.DeviceProtectedUtils.getSharedPreferences(context).getString(PREF, "") ?: "").lines().filter { it.isNotBlank() }
}
