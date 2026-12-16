// SPDX-License-Identifier: GPL-3.0-only
package com.plinthscapes.keyboard.glide

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class GlideDecoderTest {
    private val keyW = 100f
    private val keyH = 150f
    private val rows = listOf("qwertyuiop" to 0f, "asdfghjkl" to 0.5f, "zxcvbnm" to 1.5f)
    private val keys = rows.flatMapIndexed { r, (letters, offset) ->
        letters.mapIndexed { i, c -> GlideKey(c, (i + offset) * keyW + keyW / 2, r * keyH + keyH / 2, keyW, keyH) }
    }
    private val keyOf = keys.associateBy { it.char }

    private val words = """
        the:255 to:250 and:250 you:245 that:240 this:235 have:235 for:230 with:230 not:228 are:228 but:225
        what:225 can:222 will:222 all:220 just:220 your:220 out:218 about:218 like:218 get:216 how:216 when:215
        one:215 know:214 there:214 time:212 good:212 work:210 some:210 site:200 make:208 then:206 them:206
        here:206 would:206 come:204 want:204 think:204 back:204 going:204 tomorrow:200 today:204 meeting:190
        cement:170 concrete:165 quotation:150 payment:180 client:175 house:190 water:195 floor:180 flour:150
        great:200 grate:120 there:214 three:200 where:206 were:206 wear:150 sure:205 sore:120 call:204 cell:150
        hello:200 help:200 hell:150 pool:160 poll:150 pole:140 pile:140 plan:180 plane:160 planet:150 please:205
        thanks:205 thank:200 money:195 morning:195 evening:180 send:198 sent:196 sand:170 steel:160 still:200
        brick:150 bricks:150 labour:140 labor:140 drawing:160 design:180 office:190 don't:220 it's:220
    """.trimIndent().split(Regex("\\s+")).filter { it.isNotBlank() }.map { val (w, f) = it.split(':'); GlideWord(w, f.toInt()) }

    private val decoder = GlideDecoder(keys, words)

    /** A human-like swipe: through the key centres, with wobble and some missed corners. */
    private fun swipe(word: String, rnd: Random, wobble: Float): Pair<FloatArray, FloatArray> {
        val xs = ArrayList<Float>(); val ys = ArrayList<Float>()
        val pts = word.filter { it.isLetter() }.map { keyOf[it]!! }.map { (it.centerX + (rnd.nextFloat() - 0.5f) * wobble * keyW) to (it.centerY + (rnd.nextFloat() - 0.5f) * wobble * keyH) }
        for (i in 0 until pts.size - 1) {
            val (x1, y1) = pts[i]; val (x2, y2) = pts[i + 1]
            val steps = 12
            for (s in 0 until steps) { val t = s / steps.toFloat(); xs += x1 + (x2 - x1) * t; ys += y1 + (y2 - y1) * t }
        }
        xs += pts.last().first; ys += pts.last().second
        return xs.toFloatArray() to ys.toFloatArray()
    }

    private fun top(word: String, rnd: Random = Random(1), wobble: Float = 0.3f, prior: (String) -> Double = { 0.0 }): List<String> {
        val (xs, ys) = swipe(word, rnd, wobble)
        return decoder.decode(xs, ys, xs.size, 5, prior).map { it.word }
    }

    @Test fun cleanSwipesFindTheWord() {
        for (w in listOf("the", "and", "today", "tomorrow", "meeting", "quotation", "payment", "concrete", "please", "thanks", "morning")) {
            assertEquals(w, top(w, wobble = 0f).first())
        }
    }

    @Test fun sloppySwipesMostlyFindTheWord() {
        val test = listOf("you", "that", "have", "what", "about", "think", "going", "client", "house", "water", "office", "design", "money", "evening", "drawing", "steel", "cement", "hello", "work", "send")
        var hits = 0; var inTop3 = 0
        val rnd = Random(42)
        for (round in 0 until 5) for (w in test) {
            val r = top(w, rnd, 0.6f)
            if (r.firstOrNull() == w) hits++
            if (w in r.take(3)) inTop3++
        }
        val total = test.size * 5
        println("glide accuracy: top1 $hits/$total, top3 $inTop3/$total")
        assertTrue("top-1 accuracy too low: $hits/$total", hits >= total * 0.75)
        assertTrue("top-3 accuracy too low: $inTop3/$total", inTop3 >= total * 0.9)
    }

    @Test fun apostropheWordsCanBeSwiped() {
        assertTrue(top("dont", wobble = 0f).contains("don't"))
    }

    @Test fun doubledLettersPreferTheDoubledWord() {
        // "pool" and "pol" share the same keys; the word list only has pool/poll/pole
        val r = top("pool", wobble = 0f)
        assertTrue(r.take(2).contains("pool"))
    }

    @Test fun personalPriorBreaksTies() {
        // "were" vs "wear" vs "where"... the user writes "wear" a lot
        val plain = top("wear", wobble = 0f)
        assertTrue(plain.contains("wear"))
        val boosted = top("wear", wobble = 0f) { if (it == "wear") 3.0 else 0.0 }
        assertEquals("wear", boosted.first())
    }

    @Test fun emptyAndTinySwipesGiveNothing() {
        assertTrue(decoder.decode(floatArrayOf(10f), floatArrayOf(10f), 1, 5).isEmpty())
        assertTrue(GlideDecoder(emptyList(), words).decode(floatArrayOf(1f, 200f), floatArrayOf(1f, 1f), 2, 5).isEmpty())
    }

    @Test fun decodingIsFast() {
        val many = (0 until 60_000).map { i -> GlideWord(words[i % words.size].word + "abcdefghij"[i % 10] + "klmnopq"[i % 7], 1 + i % 200) } + words
        val big = GlideDecoder(keys, many)
        val (xs, ys) = swipe("tomorrow", Random(3), 0.3f)
        big.decode(xs, ys, xs.size, 5) // warm up the cache
        val t0 = System.nanoTime()
        repeat(10) { big.decode(xs, ys, xs.size, 5) }
        val ms = (System.nanoTime() - t0) / 1e6 / 10
        println("glide decode with 60k words: ${"%.1f".format(ms)} ms")
        assertTrue("too slow: $ms ms", ms < 150)
    }
}
