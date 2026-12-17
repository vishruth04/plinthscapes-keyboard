/*
 * Plinthscapes Keyboard - smart chips: answers that appear in the suggestion strip after "=".
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * Works fully offline. Typing ends with "=" and the strip offers:
 *  - a calculation:          "1250*12="        -> 15,000 | 15000 | Fifteen Thousand
 *    (x, ×, ÷ and % work: "50000*18%=" -> 9,000, "100000+18%=" -> 1,18,000)
 *  - an amount in Indian style and in words: "159300=" -> 1,59,300 | Rupees One Lakh Fifty-Nine Thousand Three Hundred Only
 *  - land and length units:   "1200 sqft="  -> 111.48 sq.m | 2.75 cents | 0.5 ground
 *                             "2 grounds=" -> 4,800 sq.ft, "5 cents=" -> 2,178 sq.ft, "12 ft=" -> 3.66 m
 *  - dates and time:          "today=" -> 16 Dec 2026 | 16/12/2026 | Wednesday, 16 December 2026
 *  - the user's saved snippets: "gst=" -> the saved GST number, "addr=" -> the office address
 * The GST helper is only the % sign: nothing adds GST unless the user types it.
 */
package com.plinthscapes.keyboard.chips

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor

/** One answer. [deleteBefore] characters before the cursor are removed before [text] is inserted. */
data class Chip(val text: String, val deleteBefore: Int)

object SmartChips {
    /** Land units in square feet (Tamil Nadu: 1 cent = 435.6 sq.ft, 1 ground = 2,400 sq.ft). */
    private val areaUnits = linkedMapOf(
        "sqft" to 1.0, "sq.ft" to 1.0, "sqfeet" to 1.0, "sft" to 1.0, "ft2" to 1.0, "squarefeet" to 1.0,
        "sqm" to 10.7639104, "sq.m" to 10.7639104, "m2" to 10.7639104, "sqmt" to 10.7639104, "squaremetre" to 10.7639104, "squaremeter" to 10.7639104,
        "cent" to 435.6, "cents" to 435.6,
        "ground" to 2400.0, "grounds" to 2400.0,
        "acre" to 43560.0, "acres" to 43560.0,
        "hectare" to 107639.104, "hectares" to 107639.104, "ha" to 107639.104,
        "sqyd" to 9.0, "sq.yd" to 9.0, "sqyards" to 9.0,
    )
    /** Lengths in metres. */
    private val lengthUnits = linkedMapOf(
        "ft" to 0.3048, "feet" to 0.3048, "foot" to 0.3048,
        "in" to 0.0254, "inch" to 0.0254, "inches" to 0.0254,
        "m" to 1.0, "mt" to 1.0, "metre" to 1.0, "meter" to 1.0, "metres" to 1.0, "meters" to 1.0,
        "mm" to 0.001, "cm" to 0.01,
    )

    private val tail = Regex("""[0-9₹.,+\-*/x×÷%() a-zA-Z]+=$""")

    /** Chips for the text before the cursor, or an empty list. Never throws. */
    fun compute(textBeforeCursor: CharSequence?, today: LocalDate = LocalDate.now(), now: LocalTime = LocalTime.now(),
                snippets: Map<String, String> = emptyMap()): List<Chip> {
        if (textBeforeCursor.isNullOrEmpty() || textBeforeCursor.last() != '=') return emptyList()
        val text = textBeforeCursor.toString()
        snippetChips(text, snippets)?.let { return it }
        val m = tail.find(text.takeLast(60)) ?: return emptyList()
        // take the expression back to the start of the line, a space after a word, or the start of the match
        val raw = m.value.dropLast(1)
        return try {
            dateChips(raw, today, now) ?: unitChips(raw) ?: numberChips(raw) ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    // ---------------- saved snippets ----------------
    /** "gst=" -> the saved text for "gst" (names are letters/digits, any case), replacing "gst=". */
    private fun snippetChips(text: String, snippets: Map<String, String>): List<Chip>? {
        if (snippets.isEmpty()) return null
        val m = Regex("""(?:^|[^A-Za-z0-9])([A-Za-z0-9]{1,20})=$""").find(text) ?: return null
        val name = m.groupValues[1]
        val value = snippets.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value ?: return null
        return listOf(Chip(value, name.length + 1))
    }

    /** Parses the snippet settings text: one "name = text" per line; "\\n" in the text becomes a new line. */
    fun parseSnippets(settingsText: String?): Map<String, String> {
        if (settingsText.isNullOrBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (line in settingsText.lines()) {
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val name = line.substring(0, eq).trim()
            val value = line.substring(eq + 1).trim().replace("\\n", "\n")
            if (name.matches(Regex("[A-Za-z0-9]{1,20}")) && value.isNotEmpty()) out[name] = value
        }
        return out
    }

    // ---------------- dates ----------------
    private fun dateChips(raw: String, today: LocalDate, now: LocalTime): List<Chip>? {
        val word = raw.trimEnd().substringAfterLast(' ').lowercase(Locale.ROOT)
        val date = when (word) {
            "today", "date" -> today
            "tomorrow" -> today.plusDays(1)
            "yesterday" -> today.minusDays(1)
            "now", "time" -> null
            else -> return null
        }
        val del = raw.length - raw.trimEnd().length + word.length + 1
        if (date == null) return listOf(Chip(now.format(DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH)), del),
            Chip(now.format(DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)), del))
        return listOf(
            Chip(date.format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)), del),
            Chip(date.format(DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.ENGLISH)), del),
            Chip(date.format(DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy", Locale.ENGLISH)), del),
        )
    }

    // ---------------- units ----------------
    private val unitPattern = Regex("""(\d[\d,]*(?:\.\d+)?)\s*([a-zA-Z][a-zA-Z.0-9]*)\s*$""")

    private fun unitChips(raw: String): List<Chip>? {
        val m = unitPattern.find(raw) ?: return null
        val value = parseNumber(m.groupValues[1]) ?: return null
        val unit = m.groupValues[2].lowercase(Locale.ROOT).replace(" ", "")
        areaUnits[unit]?.let { perUnit ->
            val sqft = value * perUnit
            val out = ArrayList<String>()
            if (perUnit != 1.0) out += "${indian(sqft, 0)} sq.ft"
            if (perUnit != 10.7639104) out += "${indian(sqft / 10.7639104, 2)} sq.m"
            if (perUnit != 435.6) out += "${indian(sqft / 435.6, 2)} cents"
            if (perUnit != 2400.0 && sqft >= 600) out += "${indian(sqft / 2400.0, 2)} grounds"
            if (perUnit != 43560.0 && sqft >= 20000) out += "${indian(sqft / 43560.0, 3)} acres"
            return out.take(4).map { Chip(it, 0) }
        }
        lengthUnits[unit]?.let { perUnit ->
            val metres = value * perUnit
            val out = ArrayList<String>()
            if (perUnit != 1.0) out += "${indian(metres, 2)} m"
            if (perUnit != 0.3048) out += "${indian(metres / 0.3048, 2)} ft"
            if (perUnit == 0.3048 || perUnit == 1.0) out += feetInches(metres)
            if (perUnit != 0.001 && metres < 10) out += "${indian(metres * 1000, 0)} mm"
            return out.distinct().take(4).map { Chip(it, 0) }
        }
        return null
    }

    private fun feetInches(metres: Double): String {
        val totalInches = metres / 0.0254
        var feet = floor(totalInches / 12).toInt()
        var inches = Math.round(totalInches - feet * 12).toInt()
        if (inches == 12) { feet++; inches = 0 }
        return "$feet'$inches\""
    }

    // ---------------- numbers and calculations ----------------
    private fun numberChips(raw: String): List<Chip>? {
        // the expression: digits, operators and brackets at the end of the text (letters only as "x" between numbers)
        // a leading minus or decimal point belongs to the number ("-5*2=", ".5*2="), but not a hyphen inside a word ("Room-12")
        val exprMatch = Regex("""[₹(]*\s*(?:(?<![\p{L}\p{N}])(?:-\.?|\.))?\d[\d.,+\-*/xX×÷%()₹ ]*$""").find(raw) ?: return null
        var expr = exprMatch.value
        val exprStart = exprMatch.range.first + (expr.length - expr.trimStart().length)
        // "rs" / "rs." before the amount marks it as money too
        val before = raw.substring(0, exprStart).trimEnd().lowercase(Locale.ROOT)
        val money = expr.contains('₹') || before.endsWith("rs") || before.endsWith("rs.") || before.endsWith("inr")
        expr = expr.trim()
        val hasOperator = Regex("""\d\s*[)%]?\s*[+\-*/xX×÷]\s*[(₹]*\s*[.]?\d""").containsMatchIn(expr) || expr.contains('%')
        val value = Calc(expr.replace("₹", "")).parse() ?: return null
        if (value.isNaN() || value.isInfinite() || abs(value) >= 1e15) return null
        val decimals = if (abs(value - Math.round(value)) < 1e-9) 0 else 2
        val words = inWords(value)
        if (hasOperator) {
            // keep "1250*12=" and add the answer after it
            val list = arrayListOf(Chip(indian(value, decimals), 0), Chip(plain(value, decimals), 0))
            if (words != null) list += Chip(if (money) "Rupees $words Only" else words, 0)
            return list.distinctBy { it.text }
        }
        // a single number: offer it in Indian style and in words, replacing the number and the "="
        if (abs(value) < 1000 && decimals == 0 && !money) return null // nothing useful to add for small numbers
        val del = raw.length - exprStart + 1
        val rupeeSign = expr.contains('₹')
        val list = arrayListOf(Chip((if (rupeeSign) "₹" else "") + indian(value, decimals), del))
        // after a typed "Rs." the words go without a second "Rupees"
        if (words != null) list += Chip(if (money && !rupeeSign) "$words Only" else "Rupees $words Only", del)
        list += Chip(short(value), del)
        return list.distinctBy { it.text }
    }

    /** Recursive-descent calculator: + - * / x × ÷, brackets, and % ("a*18%" = 18% of a, "a+18%" = a plus 18%). */
    private class Calc(s: String) {
        private val t = s.replace(",", "").replace(" ", "").replace('×', '*').replace('÷', '/').replace('x', '*').replace('X', '*')
        private var i = 0
        fun parse(): Double? { val v = expr(); return if (i == t.length) v else null }
        private fun expr(): Double {
            var v = term()
            while (i < t.length && (t[i] == '+' || t[i] == '-')) {
                val op = t[i++]
                val start = i
                val r = term()
                val isPercent = i > start && t[i - 1] == '%'
                val rr = if (isPercent) v * r else r // r already divided by 100
                v = if (op == '+') v + rr else v - rr
            }
            return v
        }
        private fun term(): Double {
            var v = factor()
            while (i < t.length && (t[i] == '*' || t[i] == '/')) {
                val op = t[i++]
                val r = factor()
                v = if (op == '*') v * r else v / r
            }
            return v
        }
        private fun factor(): Double {
            if (i < t.length && t[i] == '-') { i++; return -factor() }
            var v: Double
            if (i < t.length && t[i] == '(') {
                i++; v = expr()
                if (i < t.length && t[i] == ')') i++ else throw IllegalArgumentException("bracket")
            } else {
                val start = i
                while (i < t.length && (t[i].isDigit() || t[i] == '.')) i++
                if (start == i) throw IllegalArgumentException("number expected")
                v = t.substring(start, i).toDouble()
            }
            if (i < t.length && t[i] == '%') { i++; v /= 100 }
            return v
        }
    }

    private fun parseNumber(s: String): Double? = s.replace(",", "").toDoubleOrNull()

    /** 1234567.5 -> "12,34,567.50" (Indian grouping). */
    fun indian(value: Double, decimals: Int): String {
        val bd = BigDecimal(value).setScale(decimals, RoundingMode.HALF_UP)
        val neg = bd.signum() < 0
        val s = bd.abs().toPlainString()
        val intPart = s.substringBefore('.')
        val frac = if (s.contains('.')) "." + s.substringAfter('.') else ""
        val grouped = if (intPart.length <= 3) intPart else {
            val last3 = intPart.takeLast(3)
            val rest = intPart.dropLast(3)
            rest.reversed().chunked(2).joinToString(",").reversed() + "," + last3
        }
        return (if (neg) "-" else "") + grouped + frac.trimDecimalZerosIfWhole()
    }

    private fun String.trimDecimalZerosIfWhole() = if (this == ".00" || this == ".000" || this == ".0") "" else this

    private fun plain(value: Double, decimals: Int): String =
        BigDecimal(value).setScale(decimals, RoundingMode.HALF_UP).toPlainString().let { if (it.endsWith(".00")) it.dropLast(3) else it }

    /** 159300 -> "1.59 lakh", 15930000 -> "1.59 crore". */
    private fun short(value: Double): String = when {
        abs(value) >= 1e7 -> "${trim2(value / 1e7)} crore"
        abs(value) >= 1e5 -> "${trim2(value / 1e5)} lakh"
        abs(value) >= 1e3 -> "${trim2(value / 1e3)} thousand"
        else -> plain(value, 2)
    }

    private fun trim2(v: Double) = BigDecimal(v).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()

    private val ones = arrayOf("", "One", "Two", "Three", "Four", "Five", "Six", "Seven", "Eight", "Nine", "Ten", "Eleven", "Twelve",
        "Thirteen", "Fourteen", "Fifteen", "Sixteen", "Seventeen", "Eighteen", "Nineteen")
    private val tens = arrayOf("", "", "Twenty", "Thirty", "Forty", "Fifty", "Sixty", "Seventy", "Eighty", "Ninety")

    private fun below100(n: Int): String = if (n < 20) ones[n] else tens[n / 10] + if (n % 10 != 0) "-" + ones[n % 10] else ""
    private fun below1000(n: Int): String {
        val h = n / 100; val r = n % 100
        return listOfNotNull(if (h > 0) "${ones[h]} Hundred" else null, if (r > 0) below100(r) else null).joinToString(" ")
    }

    /** Indian-system words: 15930000.5 -> "One Crore Fifty-Nine Lakh Thirty Thousand and Fifty Paise". Null if negative or too big. */
    fun inWords(value: Double): String? {
        if (value < 0 || value >= 1e13) return null
        val bd = BigDecimal(value).setScale(2, RoundingMode.HALF_UP)
        var n = bd.toBigInteger().toLong()
        val paise = bd.remainder(BigDecimal.ONE).movePointRight(2).toInt()
        val parts = ArrayList<String>()
        val crore = n / 10_000_000; n %= 10_000_000
        val lakh = n / 100_000; n %= 100_000
        val thousand = n / 1000; n %= 1000
        if (crore > 0) parts += (if (crore >= 1000) inWords(crore.toDouble())!! else if (crore >= 100) below1000(crore.toInt()) else below100(crore.toInt())) + " Crore"
        if (lakh > 0) parts += below100(lakh.toInt()) + " Lakh"
        if (thousand > 0) parts += below100(thousand.toInt()) + " Thousand"
        if (n > 0) parts += below1000(n.toInt())
        var words = if (parts.isEmpty()) "Zero" else parts.joinToString(" ")
        if (paise > 0) words += " and ${below100(paise)} Paise"
        return words
    }
}
