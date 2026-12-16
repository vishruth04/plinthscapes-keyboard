/*
 * Plinthscapes Keyboard - open swipe (glide) typing decoder.
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * Pure Kotlin, no Google library needed. Based on the statistical method described by
 * Etienne Desticourt for AnySoftKeyboard (github.com/AnySoftKeyboard/AnySoftKeyboard/pull/1870)
 * and FlorisBoard's StatisticalGlideTypingClassifier (Apache-2.0, The FlorisBoard Contributors):
 * every candidate word gets an "ideal" path through its key centres; the swipe is compared with it by
 * shape (after scaling to a unit box) and by location, and the result is combined with how common the
 * word is and with the user's own personal memory.
 *
 * Changes from FlorisBoard: log-space scoring with a word-frequency prior and a personal prior,
 * caching of the resampled ideal paths, apostrophe-free matching ("dont" -> "don't"), loop-free doubled letters,
 * and a pruning step that also tolerates the first/last key being a near miss.
 */
package com.plinthscapes.keyboard.glide

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** One letter key: its character and centre and size in keyboard pixels. */
data class GlideKey(val char: Char, val centerX: Float, val centerY: Float, val width: Float, val height: Float)

/** A word that can be swiped, with how common it is (0-255, like the dictionaries). */
data class GlideWord(val word: String, val frequency: Int)

/** A candidate word with its total score and the parts it is made of (kept so the weights can be tuned later). */
data class GlideResult(val word: String, val score: Double, val shape: Double = 0.0, val location: Double = 0.0,
                       val freq: Double = 0.0, val ends: Double = 0.0, val prior: Double = 0.0)

/** Weights of the score parts; tuned every night from the user's own swipes. */
data class GlideScoreWeights(val shape: Double = 1.0, val location: Double = 1.0, val freq: Double = 1.0, val prior: Double = 1.0)

class GlideDecoder(keys: List<GlideKey>, words: List<GlideWord>) {
    @Volatile var weights = GlideScoreWeights()
    private val keyByChar = HashMap<Char, GlideKey>()
    private val keyList: List<GlideKey>
    private val radius: Float
    /** words grouped by (first key, last key) */
    private val byEnds = HashMap<Long, ArrayList<Candidate>>()
    val wordCount: Int

    private class Candidate(val word: String, val keys: CharArray, val frequency: Int) {
        var idealLength = -1f
        var resampled: Path? = null
        var normalized: Path? = null
    }

    init {
        keys.forEach { keyByChar[it.char.lowercaseChar()] = it }
        keyList = keyByChar.values.toList()
        radius = keyList.map { min(it.width, it.height) }.sorted().let { if (it.isEmpty()) 1f else it[it.size / 2] }
        var n = 0
        for (w in words) {
            val ks = keysFor(w.word) ?: continue
            if (ks.size < 2) continue
            byEnds.getOrPut(pair(ks.first(), ks.last())) { ArrayList() } += Candidate(w.word, ks, w.frequency)
            n++
        }
        wordCount = n
    }

    /** The key characters a word passes over, or null if a letter has no key on this layout. */
    private fun keysFor(word: String): CharArray? {
        val out = StringBuilder(word.length)
        for (c in word) {
            if (c == '\'' || c == '-') continue // swiped without the apostrophe or hyphen
            val lc = c.lowercaseChar()
            val k = when {
                keyByChar.containsKey(lc) -> lc
                else -> Normalizer.normalize(lc.toString(), Normalizer.Form.NFD).firstOrNull()?.takeIf { keyByChar.containsKey(it) }
            } ?: return null
            out.append(k)
        }
        return out.toString().toCharArray()
    }

    /**
     * Decode a swipe.
     * @param xs, ys the touch points in keyboard pixels, [count] of them
     * @param prior extra log-score per word from context and the personal memory (0 = neutral)
     */
    fun decode(xs: FloatArray, ys: FloatArray, count: Int, limit: Int, prior: (String) -> Double = { 0.0 }): List<GlideResult> {
        if (count < 2 || keyList.isEmpty()) return emptyList()
        val user = Path(count)
        var lastX = Float.NaN; var lastY = Float.NaN
        val minStep = radius / 4
        for (i in 0 until count) {
            if (!lastX.isNaN() && dist(lastX, lastY, xs[i], ys[i]) < minStep && i != count - 1) continue
            user.add(xs[i], ys[i]); lastX = xs[i]; lastY = ys[i]
        }
        if (user.size < 2) return emptyList()
        val userLength = user.length()
        val userSampled = user.resample(SAMPLES)
        val userNorm = userSampled.normalized()

        val starts = nearestKeys(user.xs[0], user.ys[0], 3)
        val ends = nearestKeys(user.xs[user.size - 1], user.ys[user.size - 1], 3)
        val results = ArrayList<GlideResult>()
        for (s in starts) for (e in ends) {
            val list = byEnds[pair(s.char, e.char)] ?: continue
            // nearer start/end keys are more likely
            val endsPenalty = -0.5 * (keyMiss(s, user.xs[0], user.ys[0]) + keyMiss(e, user.xs[user.size - 1], user.ys[user.size - 1]))
            for (c in list) {
                if (c.idealLength < 0) synchronized(c) { if (c.idealLength < 0) c.idealLength = ideal(c.keys).length() }
                if (abs(c.idealLength - userLength) > LENGTH_THRESHOLD * radius) continue
                val sampled = c.resampled ?: synchronized(c) {
                    c.resampled ?: ideal(c.keys).resample(SAMPLES).also { c.resampled = it; c.normalized = it.normalized() }
                }
                val norm = c.normalized!!
                val shape = shapeDistance(norm, userNorm)
                val location = locationDistance(sampled, userSampled)
                val shapeLog = -0.5 * sq(shape / SHAPE_STD)
                val locationLog = -0.5 * sq(location / (LOCATION_STD * radius))
                val freqLog = FREQ_WEIGHT * ln(1.0 + c.frequency)
                val p = prior(c.word)
                val w = weights
                val score = w.shape * shapeLog + w.location * locationLog + w.freq * freqLog + endsPenalty + w.prior * p
                results += GlideResult(c.word, score, shapeLog, locationLog, freqLog, endsPenalty, p)
            }
        }
        // the same word can appear from several start/end pairs: keep its best score
        return results.groupBy { it.word.lowercase(Locale.ROOT) }.values.map { g -> g.maxBy { it.score } }
            .sortedByDescending { it.score }.take(limit)
    }

    /** How far the touch was from the key centre, in key radii. */
    private fun keyMiss(k: GlideKey, x: Float, y: Float) = (dist(k.centerX, k.centerY, x, y) / radius).toDouble()

    private fun nearestKeys(x: Float, y: Float, n: Int): List<GlideKey> =
        keyList.sortedBy { dist(it.centerX, it.centerY, x, y) }.take(n)
            .filter { dist(it.centerX, it.centerY, x, y) < radius * 1.6f }.ifEmpty { keyList.sortedBy { dist(it.centerX, it.centerY, x, y) }.take(1) }

    /**
     * The ideal path: key centre to key centre. A doubled letter ("pool", "lull") is passed once, because
     * people swipe through it without a loop; the word frequency then decides between "pool" and "pol".
     */
    private fun ideal(keys: CharArray): Path {
        val p = Path(keys.size)
        var prev = '\u0000'
        for (ch in keys) {
            if (ch == prev) continue
            val k = keyByChar[ch] ?: continue
            p.add(k.centerX, k.centerY)
            prev = ch
        }
        if (p.size == 1) p.add(p.xs[0], p.ys[0])
        return p
    }

    private fun shapeDistance(a: Path, b: Path): Double {
        var t = 0.0
        for (i in 0 until SAMPLES) t += dist(a.x(i), a.y(i), b.x(i), b.y(i))
        return t
    }

    private fun locationDistance(a: Path, b: Path): Double {
        var t = 0.0
        for (i in 0 until SAMPLES) t += abs(a.x(i) - b.x(i)) + abs(a.y(i) - b.y(i))
        return t / SAMPLES / 2
    }

    class Path(capacity: Int) {
        var xs = FloatArray(max(capacity, 2)); var ys = FloatArray(max(capacity, 2)); var size = 0
        fun add(x: Float, y: Float) {
            if (size == xs.size) { xs = xs.copyOf(size * 2); ys = ys.copyOf(size * 2) }
            xs[size] = x; ys[size] = y; size++
        }
        fun x(i: Int) = xs[min(i, size - 1)]
        fun y(i: Int) = ys[min(i, size - 1)]
        fun length(): Float { var l = 0f; for (i in 1 until size) l += dist(xs[i - 1], ys[i - 1], xs[i], ys[i]); return l }

        /** Exactly [n] points spread evenly along the path. */
        fun resample(n: Int): Path {
            val out = Path(n)
            val total = length()
            if (size < 2 || total <= 0f) { repeat(n) { out.add(xs[0], ys[0]) }; return out }
            val step = total / (n - 1)
            out.add(xs[0], ys[0])
            var seg = 1; var segStartX = xs[0]; var segStartY = ys[0]
            var remainingInSeg = dist(segStartX, segStartY, xs[1], ys[1])
            var need = step
            while (out.size < n - 1 && seg < size) {
                if (remainingInSeg >= need) {
                    val segLen = dist(segStartX, segStartY, xs[seg], ys[seg])
                    val t = if (segLen == 0f) 0f else need / segLen
                    segStartX += (xs[seg] - segStartX) * t; segStartY += (ys[seg] - segStartY) * t
                    remainingInSeg -= need
                    out.add(segStartX, segStartY)
                    need = step
                } else {
                    need -= remainingInSeg
                    segStartX = xs[seg]; segStartY = ys[seg]
                    seg++
                    if (seg < size) remainingInSeg = dist(segStartX, segStartY, xs[seg], ys[seg])
                }
            }
            while (out.size < n) out.add(xs[size - 1], ys[size - 1])
            return out
        }

        /** Scaled so the longer side of the bounding box is 1, centred on 0. */
        fun normalized(): Path {
            var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
            for (i in 0 until size) { minX = min(minX, xs[i]); maxX = max(maxX, xs[i]); minY = min(minY, ys[i]); maxY = max(maxY, ys[i]) }
            val side = max(max(maxX - minX, maxY - minY), 0.00001f)
            val cx = (minX + maxX) / 2; val cy = (minY + maxY) / 2
            val out = Path(size)
            for (i in 0 until size) out.add((xs[i] - cx) / side, (ys[i] - cy) / side)
            return out
        }
    }

    companion object {
        const val SAMPLES = 100
        /** Allowed difference between swipe length and ideal path length, in key radii (FlorisBoard: 8.42). */
        const val LENGTH_THRESHOLD = 8.42f
        /** Spread of shape differences for the same word, for 100 samples of a unit-box path (FlorisBoard 22.08 at 200). */
        const val SHAPE_STD = 11.04
        /** Spread of location differences, in key radii (FlorisBoard). */
        const val LOCATION_STD = 0.5109f
        const val FREQ_WEIGHT = 1.0

        private fun pair(a: Char, b: Char) = (a.code.toLong() shl 32) or b.code.toLong()
        private fun sq(v: Double) = v * v
        fun dist(x1: Float, y1: Float, x2: Float, y2: Float): Float { val dx = x1 - x2; val dy = y1 - y2; return sqrt(dx * dx + dy * dy) }
    }
}
