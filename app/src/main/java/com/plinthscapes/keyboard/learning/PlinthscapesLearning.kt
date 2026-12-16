/*
 * Plinthscapes Keyboard - one shared personal memory for the keyboard process.
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.plinthscapes.keyboard.learning

import android.content.Context
import android.os.Build
import android.os.UserManager
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

object PlinthscapesLearning {
    private const val TAG = "PlinthscapesLearning"
    const val PREF_ENABLED = "plinthscapes_memory_enabled"
    const val DEFAULT_ENABLED = true

    val memory = PersonalMemory()
    private val io = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ps-memory").apply { isDaemon = true } }
    @Volatile private var store: MemoryStore? = null
    @Volatile private var loaded = false
    @Volatile private var loading = false
    @Volatile private var pendingSave: ScheduledFuture<*>? = null
    @Volatile private var savedChangeCount = 0L

    /** Ready to learn and suggest: the phone has been unlocked once and the memory file has been read. */
    val isReady: Boolean get() = loaded

    fun nowSeconds() = System.currentTimeMillis() / 1000

    /** Call often; cheap after the first time. Does nothing until the phone has been unlocked once since restart. */
    fun ensureLoaded(context: Context) {
        if (loaded || loading) return
        if (!isUserUnlocked(context)) return
        loading = true
        val app = context.applicationContext ?: context
        io.execute {
            try {
                val s = MemoryStore(app)
                try {
                    s.load(memory)
                } catch (e: Exception) {
                    // A broken or unreadable file (e.g. the key was lost after a phone reset) must never stop typing.
                    Log.w(TAG, "could not read memory, starting empty", e)
                    memory.clear()
                }
                savedChangeCount = memory.changeCount
                store = s
                loaded = true
            } finally {
                loading = false
            }
        }
    }

    /** Save soon (changes are grouped so the phone is not writing after every word). */
    fun scheduleSave() {
        if (!loaded || pendingSave?.isDone == false) return
        pendingSave = io.schedule({ saveNow() }, 20, TimeUnit.SECONDS)
    }

    /** Save now in the background, e.g. when the keyboard closes. */
    fun flush() {
        if (!loaded) return
        io.execute { saveNow() }
    }

    private fun saveNow() {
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

    /** Forget everything learned, on the phone and in the saved file. */
    fun clearAll(context: Context) {
        memory.clear()
        val app = context.applicationContext ?: context
        io.execute {
            try { (store ?: MemoryStore(app)).delete() } catch (e: Exception) { Log.w(TAG, "could not delete memory file", e) }
            savedChangeCount = memory.changeCount
        }
    }

    private fun isUserUnlocked(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return true
        val um = context.getSystemService(UserManager::class.java) ?: return true
        return um.isUserUnlocked
    }
}
