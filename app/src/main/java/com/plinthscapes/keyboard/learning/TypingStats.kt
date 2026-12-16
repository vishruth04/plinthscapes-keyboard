/*
 * Plinthscapes Keyboard - "How it's doing": week-by-week measures of how much the suggestions help.
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.plinthscapes.keyboard.learning

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

class WeekStats(val weekStart: LocalDate) {
    var letters = 0L       // letters of committed words plus one space each
    var saved = 0L         // letters the user did not type thanks to a pick or a swipe
    var commits = 0L
    var picks = 0L
    var offered = 0L       // commits where the final word was among the suggestions on offer
    var firstRight = 0L    // ... and it was the first one
    var autocorrects = 0L
    var undone = 0L
    var swipes = 0L
    var swipeFirst = 0L

    val keystrokesSaved get() = ratio(saved, letters)
    val suggestionTaken get() = ratio(picks, commits)
    val firstSuggestionRight get() = ratio(firstRight, offered)
    val autocorrectUndone get() = ratio(undone, autocorrects)
    val swipeFirstRight get() = ratio(swipeFirst, swipes)

    private fun ratio(a: Long, b: Long) = if (b == 0L) Double.NaN else a.toDouble() / b

    fun encode() = listOf(weekStart, letters, saved, commits, picks, offered, firstRight, autocorrects, undone, swipes, swipeFirst).joinToString(",")

    companion object {
        fun decode(s: String): WeekStats? = try {
            val v = s.split(',')
            WeekStats(LocalDate.parse(v[0])).apply {
                letters = v[1].toLong(); saved = v[2].toLong(); commits = v[3].toLong(); picks = v[4].toLong()
                offered = v[5].toLong(); firstRight = v[6].toLong(); autocorrects = v[7].toLong(); undone = v[8].toLong()
                swipes = v[9].toLong(); swipeFirst = v[10].toLong()
            }
        } catch (e: Exception) { null }
    }
}

class TypingStats(private val zone: ZoneId = ZoneId.systemDefault()) {
    private val weeks = java.util.TreeMap<LocalDate, WeekStats>()

    @Synchronized
    fun record(e: JournalEvent) {
        val w = weeks.getOrPut(weekOf(e.seconds)) { WeekStats(weekOf(e.seconds)) }
        when (e.type) {
            JournalEvent.COMMIT -> {
                w.commits++
                w.letters += e.word.length + 1
                when (e.method) {
                    JournalEvent.METHOD_PICKED -> { w.picks++; w.saved += (e.word.length - e.typed.length).coerceAtLeast(0) }
                    JournalEvent.METHOD_SWIPED -> {
                        w.swipes++; if (e.chosenIndex == 0) w.swipeFirst++
                        w.saved += (e.word.length - 1).coerceAtLeast(0) // one swipe instead of every letter
                    }
                    JournalEvent.METHOD_AUTOCORRECTED -> w.autocorrects++
                }
                if (e.method != JournalEvent.METHOD_SWIPED && e.chosenIndex >= 0) {
                    w.offered++; if (e.chosenIndex == 0) w.firstRight++
                }
            }
            JournalEvent.UNDO -> w.undone++
        }
        while (weeks.size > 104) weeks.pollFirstEntry()
    }

    @Synchronized
    fun latest(n: Int): List<WeekStats> = weeks.values.toList().takeLast(n).reversed()

    @Synchronized
    fun encode(): String = weeks.values.joinToString("\n") { it.encode() }

    @Synchronized
    fun decode(text: String?) {
        weeks.clear()
        text?.lines()?.mapNotNull { WeekStats.decode(it) }?.forEach { weeks[it.weekStart] = it }
    }

    private fun weekOf(seconds: Long): LocalDate =
        Instant.ofEpochSecond(seconds).atZone(zone).toLocalDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
}
