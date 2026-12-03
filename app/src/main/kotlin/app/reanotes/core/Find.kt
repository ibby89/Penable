/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

import java.text.Normalizer

/**
 * Where [query] occurs in [text], ignoring case, combining marks such as accents
 * and Arabic vowel signs, differences of spacing, and look-alike Arabic letters.
 * Ranges are in [text].
 *
 * [extracted] is for text taken out of a PDF, where the letters of an Arabic
 * joined form (lam-alef and its like) often come out in reverse order.
 */
fun findAll(text: String, query: String, extracted: Boolean = false): List<IntRange> {
    val (plain, at) = folded(text)
    val wanted = folded(query).first.trim()
    if (wanted.isEmpty()) return emptyList()
    var found = occurrences(plain, wanted, extracted)
    // Some older PDFs hold right to left text in the order it appears.
    if (found.isEmpty() && extracted && wanted.any(::isArabicOrHebrew)) {
        found = occurrences(plain, wanted.reversed(), false)
    }
    return found.map { i ->
        var end = at[i + wanted.length - 1] + 1
        // Marks sitting on the last letter belong to the match.
        while (end < text.length && isMarkOrTatweel(text[end].code)) end++
        at[i] until end
    }
}

private fun occurrences(text: String, wanted: String, joined: Boolean): List<Int> {
    val found = mutableListOf<Int>()
    var i = 0
    while (i + wanted.length <= text.length) {
        if (matches(text, i, wanted, 0, joined)) {
            found += i
            i += wanted.length
        } else i++
    }
    return found
}

private fun matches(text: String, start: Int, wanted: String, from: Int, joined: Boolean): Boolean {
    var j = from
    while (j < wanted.length) {
        if (joined) {
            // A joined form of two or three letters, read backwards.
            for (n in 2..3) {
                if (reversedJoin(text, start + j, wanted, j, n) && matches(text, start, wanted, j + n, true)) return true
            }
        }
        if (text[start + j] != wanted[j]) return false
        j++
    }
    return true
}

private const val LAM = '\u0644'
private const val MEEM = '\u0645'

private fun reversedJoin(text: String, at: Int, wanted: String, from: Int, n: Int): Boolean {
    if (from + n > wanted.length) return false
    var common = false
    for (k in 0 until n) {
        val c = wanted[from + k]
        if (c !in '\u0621'..'\u06D3' || text[at + k] != wanted[from + n - 1 - k]) return false
        if (c == LAM || c == MEEM) common = true
    }
    return common
}

private fun isArabicOrHebrew(c: Char) = c in '\u0590'..'\u08FF'

/** One shape for letters and digits that readers type interchangeably. */
private fun alike(c: Char): Char = when (c) {
    '\u0649', '\u06CC' -> '\u064A' // alef maksura and Persian yeh: yeh
    '\u06A9' -> '\u0643' // keheh: kaf
    '\u06BE', '\u06C1', '\u06D5', '\u0629' -> '\u0647' // heh forms and teh marbuta: heh
    '\u0671' -> '\u0627'
    in '\u0660'..'\u0669' -> '0' + (c - '\u0660')
    in '\u06F0'..'\u06F9' -> '0' + (c - '\u06F0')
    else -> c
}

private fun isMarkOrTatweel(c: Int): Boolean {
    val type = Character.getType(c)
    return type == Character.NON_SPACING_MARK.toInt() || type == Character.ENCLOSING_MARK.toInt() || c == 0x0640
}

/** The text reduced for matching, and for each of its characters the place it came from. */
private fun folded(text: String): Pair<String, IntArray> {
    val out = StringBuilder()
    val at = ArrayList<Int>()
    for ((i, c) in text.withIndex()) {
        val parts = if (c.isSurrogate()) c.toString() else Normalizer.normalize(c.toString(), Normalizer.Form.NFKD)
        for (p in parts) {
            if (isMarkOrTatweel(p.code) || p == LRM || p == RLM || p == '\u0000') continue
            // Any run of spacing, line breaks included, counts as one space.
            if (p.isWhitespace() || p == '\u00A0') {
                if (out.isNotEmpty() && out.last() == ' ') continue
                out.append(' ')
            } else out.append(if (p.isSurrogate()) p else alike(p.uppercaseChar().lowercaseChar()))
            at += i
        }
    }
    return out.toString() to at.toIntArray()
}
