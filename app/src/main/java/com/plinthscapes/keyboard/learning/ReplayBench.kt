/*
 * Plinthscapes Keyboard - replay test bench: measures a version of the learning on real typing before it is installed.
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * Replays journal events in order with a fresh memory (so it only ever "knows" the past) and reports, for words where
 * suggestions were on offer: first suggestion right, right word in the top 3, and an estimate of letters saved.
 * Run on the owner's data from a password-locked backup with the ReplayBenchFileTest (see PLINTHSCAPES.md).
 */
package com.plinthscapes.keyboard.learning

class BenchReport(val words: Int, val withOffer: Int, val top1: Int, val top3: Int, val lettersTyped: Long, val lettersSaved: Long) {
    val top1Rate get() = if (withOffer == 0) 0.0 else top1.toDouble() / withOffer
    val top3Rate get() = if (withOffer == 0) 0.0 else top3.toDouble() / withOffer
    val savedRate get() = if (lettersTyped == 0L) 0.0 else lettersSaved.toDouble() / lettersTyped
    override fun toString() = "words=$words offered=$withOffer first-right=${pct(top1Rate)} top3=${pct(top3Rate)} letters-saved=${pct(savedRate)}"
    private fun pct(d: Double) = String.format(java.util.Locale.ROOT, "%.1f%%", d * 100)
}

object ReplayBench {
    fun run(events: List<JournalEvent>, params: RankingParams = RankingParams(), memory: PersonalMemory = PersonalMemory()): BenchReport {
        memory.params = params
        var words = 0; var offered = 0; var top1 = 0; var top3 = 0; var typed = 0L; var saved = 0L
        val sorted = events.sortedBy { it.seconds }
        val intended = SelfTuner.intendedWords(sorted)
        for (e in sorted) {
            if (e.type == JournalEvent.COMMIT) {
                words++
                typed += e.word.length + 1
                val target = PersonalMemory.keyOf(intended[e] ?: e.word)
                if (e.candidates.size >= 2 && e.method != JournalEvent.METHOD_SWIPED && e.candidates.any { PersonalMemory.keyOf(it.word) == target }) {
                    offered++
                    val group = AppGroup.entries.getOrElse(e.group) { AppGroup.OTHER }
                    val ranked = e.candidates.sortedByDescending {
                        PersonalMemory.adjustScore(it.base, memory.multiplier(it.word, e.typed, e.context.getOrNull(0), e.context.getOrNull(1), group, e.seconds, e.context.getOrNull(2)))
                    }
                    val rank = ranked.indexOfFirst { PersonalMemory.keyOf(it.word) == target }
                    if (rank == 0) top1++
                    if (rank in 0..2) { top3++; saved += (e.word.length - e.typed.length).coerceAtLeast(0) }
                }
            }
            JournalReplay.apply(memory, e)
        }
        return BenchReport(words, offered, top1, top3, typed, saved)
    }
}
