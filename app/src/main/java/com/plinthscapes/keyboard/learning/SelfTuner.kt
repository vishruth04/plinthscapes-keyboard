/*
 * Plinthscapes Keyboard - nightly self-tuning from the typing journal.
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * Pure Kotlin. Replays the journal from the start with a fresh memory, exactly as the keyboard learned it, and at
 * every committed word asks: with these settings, where would the word the user really wanted have ranked among
 * the suggestions that were on offer? Many candidate settings are scored in the same single replay.
 * A new setting is adopted only if it is better on the training weeks AND clearly better on the most recent two weeks,
 * which it was not chosen on (a hold-out check): word by word, it must win clearly more often than it loses (a sign
 * test, about 95% sure), not just by a hair. Swipe weights are tuned the same way from the saved swipe score parts.
 * An autocorrection the user undid counts as "the user wanted what they typed", not as the corrected word.
 */
package com.plinthscapes.keyboard.learning

import java.util.Locale
import kotlin.math.exp
import kotlin.random.Random

/** Weights of the swipe score parts (see GlideDecoder). */
data class GlideWeights(val shape: Double = 1.0, val location: Double = 1.0, val freq: Double = 1.0, val prior: Double = 1.0) {
    fun encode() = listOf(shape, location, freq, prior).joinToString(",")
    companion object {
        fun decode(s: String?): GlideWeights? = try {
            val v = s!!.split(',').map { it.toDouble() }; GlideWeights(v[0], v[1], v[2], v[3])
        } catch (e: Exception) { null }
    }
}

class Score {
    var events = 0
    var top1 = 0
    var top3 = 0
    /** Per word, in order: 0 = not in top 3, 1 = in top 3, 3 = first (so two settings can be compared word by word). */
    var perEvent = ByteArray(256)
        private set
    val top1Rate get() = if (events == 0) 0.0 else top1.toDouble() / events
    val top3Rate get() = if (events == 0) 0.0 else top3.toDouble() / events
    /** What tuning maximises: mostly "first suggestion right", plus "in the strip at all". */
    val objective get() = top1Rate + 0.5 * top3Rate
    fun add(rank: Int) {
        if (events == perEvent.size) perEvent = perEvent.copyOf(events * 2)
        perEvent[events] = when (rank) { 0 -> 3; 1, 2 -> 1; else -> 0 }
        events++; if (rank == 0) top1++; if (rank in 0..2) top3++
    }
    override fun toString() = String.format(Locale.ROOT, "%.1f%% first, %.1f%% top 3 (%d words)", 100 * top1Rate, 100 * top3Rate, events)
}

class TuneResult<T>(val adopted: Boolean, val chosen: T, val currentTrain: Score, val currentHold: Score, val bestTrain: Score, val bestHold: Score, val message: String)

object SelfTuner {
    const val MIN_TRAIN = 500
    const val MIN_HOLD = 200
    const val HOLD_SECONDS = 14L * 24 * 3600
    const val MIN_GAIN = 0.005
    /** A word counts as "autocorrected but undone" when the undo comes within this time. */
    private const val UNDO_SECONDS = 120L

    /**
     * Sign test on the same words: how many words [better] ranked better than [base], and worse.
     * Clearly better = at least 8 more wins than losses and about 2 standard deviations (95%) above a coin toss.
     */
    fun clearlyBetter(better: Score, base: Score): Boolean {
        val n = minOf(better.events, base.events)
        var wins = 0; var losses = 0
        for (i in 0 until n) {
            val d = better.perEvent[i] - base.perEvent[i]
            if (d > 0) wins++ else if (d < 0) losses++
        }
        val net = wins - losses
        return net >= 8 && net >= 2 * kotlin.math.sqrt((wins + losses).toDouble())
    }

    /** For each autocorrected word the user undid, the word they really wanted (what they typed). */
    fun intendedWords(events: List<JournalEvent>): Map<JournalEvent, String> {
        val out = HashMap<JournalEvent, String>()
        val recentAuto = ArrayList<JournalEvent>()
        for (e in events) {
            if (e.type == JournalEvent.COMMIT && e.method == JournalEvent.METHOD_AUTOCORRECTED) recentAuto += e
            if (e.type == JournalEvent.UNDO) {
                val hit = recentAuto.lastOrNull { it.seconds in (e.seconds - UNDO_SECONDS)..e.seconds && PersonalMemory.keyOf(it.word) == PersonalMemory.keyOf(e.word) && it !in out }
                if (hit != null && e.typed.isNotEmpty()) out[hit] = e.typed
            }
            if (recentAuto.size > 50) recentAuto.removeAt(0)
        }
        return out
    }

    /** Score several ranking settings in one replay. Returns (train, hold-out) per setting. */
    fun evaluateRanking(events: List<JournalEvent>, settings: List<RankingParams>, holdFrom: Long): List<Pair<Score, Score>> {
        val memory = PersonalMemory()
        val scores = settings.map { Score() to Score() }
        val sorted = events.sortedBy { it.seconds }
        val intended = intendedWords(sorted)
        for (e in sorted) {
            if (e.type == JournalEvent.COMMIT && e.method != JournalEvent.METHOD_SWIPED && e.candidates.size >= 2) {
                val target = PersonalMemory.keyOf(intended[e] ?: e.word)
                if (e.candidates.any { PersonalMemory.keyOf(it.word) == target }) {
                    val group = AppGroup.entries.getOrElse(e.group) { AppGroup.OTHER }
                    settings.forEachIndexed { i, p ->
                        val rank = rankOf(target, e.candidates) { c ->
                            PersonalMemory.adjustScore(c.base, memory.multiplier(c.word, e.typed, e.context.getOrNull(0), e.context.getOrNull(1), group, e.seconds, e.context.getOrNull(2), p))
                        }
                        (if (e.seconds >= holdFrom) scores[i].second else scores[i].first).add(rank)
                    }
                }
            }
            JournalReplay.apply(memory, e)
        }
        return scores
    }

    fun evaluateGlide(events: List<JournalEvent>, settings: List<GlideWeights>, holdFrom: Long): List<Pair<Score, Score>> {
        val scores = settings.map { Score() to Score() }
        for (e in events) {
            if (e.type != JournalEvent.COMMIT || e.method != JournalEvent.METHOD_SWIPED || e.candidates.size < 2) continue
            val target = PersonalMemory.keyOf(e.word)
            if (e.candidates.none { PersonalMemory.keyOf(it.word) == target }) continue
            settings.forEachIndexed { i, w ->
                val rank = rankOf(target, e.candidates) { c -> w.shape * c.shape + w.location * c.location + w.freq * c.freq + c.ends + w.prior * c.prior }
                (if (e.seconds >= holdFrom) scores[i].second else scores[i].first).add(rank)
            }
        }
        return scores
    }

    private inline fun rankOf(target: String, candidates: List<JournalCandidate>, score: (JournalCandidate) -> Double): Int {
        var targetScore = Double.NEGATIVE_INFINITY
        for (c in candidates) if (PersonalMemory.keyOf(c.word) == target) targetScore = maxOf(targetScore, score(c))
        var better = 0
        for (c in candidates) if (PersonalMemory.keyOf(c.word) != target && score(c) > targetScore) better++
        return better
    }

    fun tuneRanking(events: List<JournalEvent>, current: RankingParams, nowSeconds: Long, random: Random = Random(nowSeconds)): TuneResult<RankingParams> {
        val trials = listOf(current) + List(30) { jitter(current, random) }
        val scores = evaluateRanking(events, trials, nowSeconds - HOLD_SECONDS)
        return choose(trials, scores, "ranking")
    }

    fun tuneGlide(events: List<JournalEvent>, current: GlideWeights, nowSeconds: Long, random: Random = Random(nowSeconds + 1)): TuneResult<GlideWeights> {
        val trials = listOf(current) + List(30) {
            fun j(v: Double) = (v * exp(random.nextDouble(-0.4, 0.4))).coerceIn(0.05, 20.0)
            GlideWeights(j(current.shape), j(current.location), j(current.freq), j(current.prior))
        }
        val scores = evaluateGlide(events, trials, nowSeconds - HOLD_SECONDS)
        return choose(trials, scores, "swipe")
    }

    /**
     * Autocorrect boldness from how often the user undid it over the last 2 weeks:
     * more than 12% undone -> a bit more careful; under 3% (with enough corrections) -> a bit bolder.
     * Small steps, kept within -0.05..+0.15 of the user's own setting. Returns (new offset, log line).
     */
    fun tuneAutocorrect(events: List<JournalEvent>, current: Float, nowSeconds: Long): Pair<Float, String> {
        val recent = events.filter { it.seconds >= nowSeconds - HOLD_SECONDS }
        val corrections = recent.count { it.type == JournalEvent.COMMIT && it.method == JournalEvent.METHOD_AUTOCORRECTED }
        val undone = recent.count { it.type == JournalEvent.UNDO }
        if (corrections < 40) return current to "autocorrect: still collecting ($corrections corrections in 2 weeks)"
        val rate = undone.toDouble() / corrections
        val pct = (rate * 100).toInt()
        return when {
            rate > 0.12 -> (current + 0.02f).coerceAtMost(0.15f).let { it to "autocorrect: $pct% undone, now more careful" }
            rate < 0.03 && corrections >= 100 -> (current - 0.01f).coerceAtLeast(-0.05f).let { it to "autocorrect: $pct% undone, now a little bolder" }
            else -> current to "autocorrect: $pct% undone, kept as is"
        }
    }

    /**
     * The last change made things worse in real use since it was adopted ([adoptedAt]): go back.
     * Only words typed after the change count, and the old setting must be clearly better on them.
     */
    fun shouldRollBack(events: List<JournalEvent>, current: RankingParams, previous: RankingParams, adoptedAt: Long): Boolean {
        val s = evaluateRanking(events, listOf(current, previous), adoptedAt)
        val (cur, prev) = s[0].second to s[1].second
        return cur.events >= MIN_HOLD && prev.objective > cur.objective && clearlyBetter(prev, cur)
    }

    private fun <T> choose(trials: List<T>, scores: List<Pair<Score, Score>>, what: String): TuneResult<T> {
        val (curTrain, curHold) = scores[0]
        if (curTrain.events < MIN_TRAIN || curHold.events < MIN_HOLD)
            return TuneResult(false, trials[0], curTrain, curHold, curTrain, curHold,
                "$what: still collecting (${curTrain.events + curHold.events} words with suggestions so far)")
        val best = scores.indices.drop(1).maxByOrNull { scores[it].first.objective } ?: 0
        val (bestTrain, bestHold) = scores[best]
        val adopted = best != 0 && bestTrain.objective > curTrain.objective &&
            bestHold.objective >= curHold.objective + MIN_GAIN && bestHold.top3Rate >= curHold.top3Rate - 0.002 &&
            clearlyBetter(bestHold, curHold)
        val msg = if (adopted) "$what: improved, last 2 weeks $curHold -> $bestHold" else "$what: kept current settings ($curHold)"
        return TuneResult(adopted, if (adopted) trials[best] else trials[0], curTrain, curHold, bestTrain, bestHold, msg)
    }

    private fun jitter(p: RankingParams, r: Random): RankingParams {
        fun j(v: Double, lo: Double, hi: Double) = (v * exp(r.nextDouble(-0.35, 0.35))).coerceIn(lo, hi)
        return RankingParams(
            wUses = j(p.wUses, 0.0, 3.0), wContext = j(p.wContext, 0.0, 10.0), wGroup = j(p.wGroup, 0.0, 3.0),
            wPicks = j(p.wPicks, 0.0, 3.0), rejectBase = j(p.rejectBase, 0.05, 0.95), undoneBase = j(p.undoneBase, 0.01, 0.9),
            maxMultiplier = j(p.maxMultiplier, 1.5, 12.0), maxCorrectionBoost = j(p.maxCorrectionBoost, 1.0, 4.0),
        )
    }
}
