/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

import java.text.Normalizer

/**
 * Where [query] occurs in [text], ignoring case and combining marks such as
 * accents and Arabic vowel signs, whatever the language. Ranges are in [text].
 */
fun findAll(text: String, query: String): List<IntRange> {
    val (plain, at) = folded(text)
    val wanted = folded(query).first
    if (wanted.isEmpty()) return emptyList()
    val found = mutableListOf<IntRange>()
    var from = 0
    while (true) {
        val i = plain.indexOf(wanted, from)
        if (i < 0) return found
        var end = at[i + wanted.length - 1] + 1
        // Marks sitting on the last letter belong to the match.
        while (end < text.length && isMarkOrTatweel(text[end].code)) end++
        found += at[i] until end
        from = i + wanted.length
    }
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
            if (isMarkOrTatweel(p.code) || p == LRM || p == RLM) continue
            out.append(if (p.isSurrogate()) p else p.uppercaseChar().lowercaseChar())
            at += i
        }
    }
    return out.toString() to at.toIntArray()
}
