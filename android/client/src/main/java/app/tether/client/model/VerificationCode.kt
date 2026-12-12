package app.tether.client.model

import app.tether.core.Sms

/** The one-time code of an incoming text, or null (the Copy code button and notification action). */
internal fun Sms.verificationCode(): String? = if (incoming) VerificationCode.extract(body) else null

/**
 * A port of TetherCore's `OTPExtractor` (ios/TetherCore/Sources/TetherCore/Util.swift): same keywords, candidates,
 * context windows and scores, so both apps offer the same code. Both are held to `protocol/vectors.json` › `otp`;
 * change them together.
 *
 * Candidates are 4–8 digit runs (or 3+3 groups such as "123-456") that are not part of a longer number, a masked
 * card ("6037**1234"), a date / time ("1403/08/30", "14:35"), a phone number ("+…") or an amount ("1,250,000").
 * The text must contain a code keyword; the candidate nearest after a keyword wins, 5–6 digits preferred, and
 * numbers next to money / card / date / time words are skipped.
 */
internal object VerificationCode {
    /** Words that announce a one-time code (lower-cased; Persian with and without hamza / ZWNJ variants). */
    private val keywords = listOf("code", "otp", "pin", "password", "passcode", "verification", "one-time", "one time",
        "security code", "کد", "رمز", "تایید", "تأیید", "پویا", "یکبار", "یک بار", "یک‌بار", "کلمه عبور", "گذرواژه")
    /** Words that mark the number next to them as something else (money, balance, card, date, time, phone). */
    private val notCode = listOf("ریال", "تومان", "مبلغ", "مانده", "موجودی", "برداشت", "واریز", "rial", "toman", "irr",
        "amount", "balance", "usd", "$", "€", "کارت", "card", "حساب", "account", "تاریخ", "date", "ساعت", "time", "ثانیه",
        "دقیقه", "seconds", "minutes", "sec", "min", "تلفن", "phone", "tel")
    private val units = listOf("ریال", "تومان", "rial", "toman", "irr", "usd", "$", "€", "ثانیه", "دقیقه", "sec", "min")

    // Android's ICU does not accept (?U). Spell out Unicode digits and whitespace so the host JVM
    // uses the same classes as Android, including non-breaking spaces and the Unicode line separators.
    private const val SPACE = """\p{Z}\x{0009}-\x{000D}\x{0085}"""
    private val candidate = Regex(
        """(?<![\p{Nd}+*/.,،٫٬\$€])(?<!\p{Nd}[-:$SPACE])(?:\p{Nd}{3}[-$SPACE]\p{Nd}{3}|\p{Nd}{4,8})""" +
            """(?![\p{Nd}*/٫٬])(?![:.,،]\p{Nd})(?![-$SPACE]\p{Nd})"""
    )

    fun extract(body: String): String? {
        val text = NumberShape.asciiDigits(body)
        // Lower-cased character by character so indexes stay those of `text`.
        val lower = String(CharArray(text.length) { text[it].lowercaseChar() })
        val keywordStarts = mutableListOf<Int>()
        val keywordEnds = mutableListOf<Int>()
        for (k in keywords) {
            var from = 0
            while (true) {
                val at = lower.indexOf(k, from)
                if (at < 0) break
                from = at + k.length
                // A Latin keyword starts a word ("pin" in "shipping" is none); Persian ones are often glued.
                if (k[0] in 'a'..'z' && at > 0 && lower[at - 1].isLetter()) continue
                keywordStarts += at; keywordEnds += at + k.length
            }
        }
        if (keywordEnds.isEmpty()) return null

        var best: Pair<Int, String>? = null
        for (m in candidate.findAll(text)) {
            val start = m.range.first
            val end = m.range.last + 1
            val code = m.value.filter { it.isDigit() }
            if (code.length !in 4..8) continue
            // Context: 14 characters on each side; bank texts are one field per line, so it stops at a line break.
            val before = lower.substring((start - 14).coerceAtLeast(0), start)
            val after = lower.substring(end, (end + 14).coerceAtMost(lower.length))
            val nearBefore = before.takeLast(9).substringAfterLast('\n')
            val nearAfter = after.take(9).substringBefore('\n')
            // Labels come before a number ("مبلغ", "card", "date"); units after it ("ریال", "seconds")…
            if (notCode.any { it in nearBefore } || units.any { it in nearAfter }) {
                // …unless a code keyword sits right before the number ("رمز: 1234 مبلغ" still is a code).
                if (keywordEnds.none { start - it in 0..4 }) continue
            }
            var score = if (code.length in 5..6) 3 else 1
            keywordEnds.map { start - it }.filter { it >= 0 }.minOrNull()?.let { score += if (it <= 3) 6 else if (it <= 30) 4 else 1 }
            keywordStarts.map { it - end }.filter { it >= 0 }.minOrNull()?.let { if (it <= 30) score += 2 } // "123456 is your code"
            if (best == null || score > best.first) best = score to code
        }
        return best?.second
    }
}
