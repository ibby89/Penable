/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

/** A line of [text] around [match], and where the match is within it. */
fun snippet(text: String, match: IntRange, before: Int = 30, after: Int = 60): Pair<String, IntRange> {
    var from = maxOf(0, match.first - before)
    var to = minOf(text.length, match.last + 1 + after)
    // Whole words, where there is a space to cut at.
    if (from > 0) text.indexOf(' ', from).takeIf { it in from until match.first }?.let { from = it + 1 }
    if (to < text.length) text.lastIndexOf(' ', to).takeIf { it > match.last }?.let { to = it }
    if (from > 0 && text[from].isLowSurrogate()) from--
    if (to < text.length && text[to].isLowSurrogate()) to++
    val head = if (from > 0) "…" else ""
    val tail = if (to < text.length) "…" else ""
    val line = head + text.substring(from, to).replace('\n', ' ') + tail
    val start = head.length + match.first - from
    return line to start..start + match.last - match.first
}
