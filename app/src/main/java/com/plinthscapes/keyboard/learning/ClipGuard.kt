/*
 * Plinthscapes Keyboard - keeps one-time codes, PINs, card and account numbers out of the clipboard history.
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * The copied text can still be pasted as usual (and is still offered once in the suggestion strip, which is handy for
 * OTPs); it is only never written into the saved clipboard history list. Pure Kotlin, unit tested.
 */
package com.plinthscapes.keyboard.learning

object ClipGuard {
    private val separators = Regex("[\\s\\-]")
    private val otpWords = Regex(
        "\\b(otp|one[ -]?time|passcode|pass code|verification code|security code|auth(entication)? code|login code|" +
            "do not share|don'?t share|never share|cvv|upi pin|m-?pin)\\b|is your code",
        RegexOption.IGNORE_CASE)
    private val shortNumber = Regex("(?<![\\p{Nd}])\\p{Nd}{4,8}(?![\\p{Nd}])")
    private val phone = Regex("^(\\+?91)?[6-9]\\d{9}$")

    /** True if [text] should not be saved in the clipboard history. [flaggedSensitive]: the app marked the clip private. */
    fun keepOutOfHistory(text: CharSequence, flaggedSensitive: Boolean): Boolean {
        if (flaggedSensitive) return true
        val t = text.toString().trim()
        if (t.isEmpty()) return false
        val compact = t.replace(separators, "")
        if (compact.isNotEmpty() && compact.length <= 24 && compact.trimStart('+').all { it in '0'..'9' }) {
            val digits = compact.trimStart('+')
            return when {
                digits.length in 4..8 -> true                 // OTP or PIN
                phone.matches(compact) -> false               // a phone number is useful to keep
                digits.length in 11..19 -> true               // card, bank account, Aadhaar
                else -> false
            }
        }
        // a whole SMS or mail like "482913 is your OTP. Do not share it."
        if (t.length <= 400 && otpWords.containsMatchIn(t) && shortNumber.containsMatchIn(t)) return true
        // a card number inside some text
        if (t.length <= 400 && containsCardNumber(t)) return true
        return false
    }

    private val cardLike = Regex("(?<![\\p{Nd}])\\p{Nd}(?:[ \\-]?\\p{Nd}){12,18}(?![\\p{Nd}])")

    private fun containsCardNumber(t: String): Boolean =
        cardLike.findAll(t).any { m -> luhn(m.value.filter { it.isDigit() }) }

    fun luhn(digits: String): Boolean {
        if (digits.length !in 13..19) return false
        var sum = 0
        var double = false
        for (i in digits.indices.reversed()) {
            var d = digits[i] - '0'
            if (double) { d *= 2; if (d > 9) d -= 9 }
            sum += d
            double = !double
        }
        return sum % 10 == 0
    }
}
