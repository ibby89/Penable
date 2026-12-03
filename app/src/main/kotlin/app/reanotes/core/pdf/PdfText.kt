/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core.pdf

import java.io.IOException
import kotlin.math.abs
import kotlin.math.hypot

/*
 * The text of a page, read from its drawing instructions. Each letter is placed
 * where it is drawn and lines are rebuilt from the places, so that Arabic with
 * vowel marks, which is often drawn out of order, still reads as written.
 * Positions are points from the top left of the page as displayed.
 */

/**
 * A line of text, with the left and right edge of each of its characters.
 * [exact] is false if a font on the page did not say how wide its letters are,
 * so that the edges are guesses.
 */
class TextLine(val text: String, val left: FloatArray, val right: FloatArray, val top: Float, val bottom: Float) {
    var exact = true
        internal set

    /** The rectangle round characters [from] to [to], as left, top, right, bottom. */
    fun around(from: Int, to: Int): FloatArray {
        var l = Float.MAX_VALUE
        var r = -Float.MAX_VALUE
        for (i in from..to) {
            l = minOf(l, left[i])
            r = maxOf(r, right[i])
        }
        return floatArrayOf(l, top, r, bottom)
    }
}

private class Glyph(val text: String, val left: Float, val right: Float, val base: Float, val size: Float)

/** a b c d e f, as in the PDF reference. */
private class Matrix(val a: Double, val b: Double, val c: Double, val d: Double, val e: Double, val f: Double) {
    operator fun times(m: Matrix) = Matrix(
        a * m.a + b * m.c, a * m.b + b * m.d, c * m.a + d * m.c, c * m.b + d * m.d,
        e * m.a + f * m.c + m.e, e * m.b + f * m.d + m.f,
    )

    fun x(x: Double, y: Double) = a * x + c * y + e
    fun y(x: Double, y: Double) = b * x + d * y + f

    companion object {
        val IDENTITY = Matrix(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
        fun shift(x: Double, y: Double) = Matrix(1.0, 0.0, 0.0, 1.0, x, y)
    }
}

private class Font(
    val wide: Boolean,
    private val unicode: Map<Int, String>,
    private val encoding: Map<Int, String>,
    private val widths: Map<Int, Double>,
    private val width: Double,
) {
    val guessed get() = !wide && widths.isEmpty()

    fun text(code: Int) = unicode[code] ?: encoding[code].orEmpty()
    fun advance(code: Int) = (widths[code] ?: width) / 1000
}

private data class State(
    val ctm: Matrix, val font: Font?, val size: Double, val spacing: Double, val wordSpacing: Double,
    val scale: Double, val leading: Double, val rise: Double,
)

private class Reader(private val pdf: PdfFile, private val display: Matrix) {
    val glyphs = ArrayList<Glyph>()
    var guessed = false
    private val fonts = HashMap<Any, Font>()

    fun run(content: ByteArray, resources: Dict, ctm: Matrix, depth: Int) {
        if (depth > 8) return
        val parser = Parser(content)
        val operands = ArrayList<Any?>()
        val saved = ArrayList<State>()
        var state = State(ctm, null, 1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
        var line = Matrix.IDENTITY
        var text = Matrix.IDENTITY
        fun number(i: Int) = (operands.getOrNull(operands.size - i) as? Number)?.toDouble() ?: 0.0
        fun move(x: Double, y: Double) {
            line = Matrix.shift(x, y) * line
            text = line
        }
        fun show(bytes: ByteArray) {
            val font = state.font ?: return
            if (font.guessed) guessed = true
            val step = if (font.wide) 2 else 1
            var i = 0
            while (i + step <= bytes.size && glyphs.size < MAX_GLYPHS) {
                var code = bytes[i].toInt() and 0xFF
                if (font.wide) code = code shl 8 or (bytes[i + 1].toInt() and 0xFF)
                i += step
                val advance = font.advance(code)
                val m = text * state.ctm * display
                val letters = font.text(code)
                if (letters.isNotEmpty()) {
                    val y = state.rise
                    val x0 = m.x(0.0, y)
                    val x1 = m.x(advance * state.size * state.scale, y)
                    val size = hypot(m.c, m.d) * state.size
                    glyphs += Glyph(
                        letters, minOf(x0, x1).toFloat(), maxOf(x0, x1).toFloat(),
                        m.y(0.0, y).toFloat(), abs(size).toFloat(),
                    )
                }
                val word = if (!font.wide && code == 32) state.wordSpacing else 0.0
                text = Matrix.shift((advance * state.size + state.spacing + word) * state.scale, 0.0) * text
            }
        }
        while (!parser.finished()) {
            val c = parser.next()
            if (c == '/'.code || c == '('.code || c == '['.code || c == '<'.code ||
                c == '-'.code || c == '+'.code || c == '.'.code || c in '0'.code..'9'.code
            ) {
                operands += parser.value()
                continue
            }
            val op = parser.word()
            if (op.isEmpty()) {
                parser.at++
                continue
            }
            when (op) {
                "true", "false", "null" -> continue
                "q" -> saved += state
                "Q" -> saved.removeLastOrNull()?.let { state = it }
                "cm" -> state = state.copy(
                    ctm = Matrix(number(6), number(5), number(4), number(3), number(2), number(1)) * state.ctm,
                )
                "BT" -> {
                    line = Matrix.IDENTITY
                    text = line
                }
                "Tf" -> {
                    val name = (operands.getOrNull(operands.size - 2) as? Name)?.value
                    state = state.copy(font = name?.let { font(resources, it) }, size = number(1))
                }
                "Tc" -> state = state.copy(spacing = number(1))
                "Tw" -> state = state.copy(wordSpacing = number(1))
                "Tz" -> state = state.copy(scale = number(1) / 100)
                "TL" -> state = state.copy(leading = number(1))
                "Ts" -> state = state.copy(rise = number(1))
                "Td" -> move(number(2), number(1))
                "TD" -> {
                    state = state.copy(leading = -number(1))
                    move(number(2), number(1))
                }
                "Tm" -> {
                    line = Matrix(number(6), number(5), number(4), number(3), number(2), number(1))
                    text = line
                }
                "T*" -> move(0.0, -state.leading)
                "Tj" -> (operands.lastOrNull() as? Str)?.let { show(it.bytes) }
                "'" -> {
                    move(0.0, -state.leading)
                    (operands.lastOrNull() as? Str)?.let { show(it.bytes) }
                }
                "\"" -> {
                    state = state.copy(wordSpacing = number(3), spacing = number(2))
                    move(0.0, -state.leading)
                    (operands.lastOrNull() as? Str)?.let { show(it.bytes) }
                }
                "TJ" -> (operands.lastOrNull() as? List<*>)?.forEach {
                    if (it is Str) show(it.bytes)
                    else if (it is Number) {
                        text = Matrix.shift(-it.toDouble() / 1000 * state.size * state.scale, 0.0) * text
                    }
                }
                "Do" -> (operands.lastOrNull() as? Name)?.let { name ->
                    val form = pdf.resolve(pdf.dict(resources["XObject"])?.get(name.value)) as? Stream
                    if (form != null && form.dict["Subtype"] == Name("Form")) {
                        val m = pdf.numbers(form.dict["Matrix"])?.takeIf { it.size == 6 }
                        val inner = if (m == null) state.ctm else Matrix(m[0], m[1], m[2], m[3], m[4], m[5]) * state.ctm
                        run(pdf.decode(form), pdf.dict(form.dict["Resources"]) ?: resources, inner, depth + 1)
                    }
                }
                // A picture written into the drawing itself: step over its bytes.
                "ID" -> {
                    var i = parser.at
                    while (i + 2 < content.size && !(content[i] == 'E'.code.toByte() && content[i + 1] == 'I'.code.toByte() &&
                            isSpace(content[i - 1].toInt()) && isSpace(content[i + 2].toInt()))
                    ) i++
                    parser.at = minOf(i + 2, content.size)
                }
            }
            operands.clear()
        }
    }

    private fun font(resources: Dict, name: String): Font? {
        val entry = pdf.dict(resources["Font"])?.get(name) ?: return null
        return fonts.getOrPut(entry) { load(pdf.dict(entry) ?: return null) }
    }

    private fun load(dict: Dict): Font {
        val unicode = (pdf.resolve(dict["ToUnicode"]) as? Stream)?.let { unicodeMap(pdf.decode(it)) }.orEmpty()
        val widths = HashMap<Int, Double>()
        if (dict["Subtype"] == Name("Type0")) {
            val child = pdf.dict((pdf.resolve(dict["DescendantFonts"]) as? List<*>)?.firstOrNull())
            val list = pdf.resolve(child?.get("W")) as? List<*> ?: emptyList<Any?>()
            var i = 0
            while (i + 1 < list.size) {
                val first = (pdf.resolve(list[i]) as? Number)?.toInt() ?: break
                val second = pdf.resolve(list[i + 1])
                if (second is List<*>) {
                    second.forEachIndexed { k, w -> (pdf.resolve(w) as? Number)?.let { widths[first + k] = it.toDouble() } }
                    i += 2
                } else {
                    val last = (second as? Number)?.toInt() ?: break
                    val w = (pdf.resolve(list.getOrNull(i + 2)) as? Number)?.toDouble() ?: break
                    for (code in first..minOf(last, first + 0xFFFF)) widths[code] = w
                    i += 3
                }
            }
            val usual = (pdf.resolve(child?.get("DW")) as? Number)?.toDouble() ?: 1000.0
            return Font(true, unicode, emptyMap(), widths, usual)
        }
        val first = (pdf.resolve(dict["FirstChar"]) as? Number)?.toInt() ?: 0
        // Type 3 fonts measure in units of their own.
        val unit = if (dict["Subtype"] == Name("Type3")) (pdf.numbers(dict["FontMatrix"])?.get(0) ?: 0.001) * 1000 else 1.0
        pdf.numbers(dict["Widths"])?.forEachIndexed { i, w -> widths[first + i] = w * unit }
        return Font(false, unicode, encoding(dict), widths, 500.0)
    }

    /** For fonts with no map to Unicode: what the named encoding says each byte is. */
    private fun encoding(dict: Dict): Map<Int, String> {
        val encoding = pdf.resolve(dict["Encoding"])
        val base = if (encoding is Name) encoding else pdf.dict(encoding)?.get("BaseEncoding")
        val charset = if (base == Name("MacRomanEncoding")) {
            runCatching { charset("x-MacRoman") }.getOrDefault(Charsets.ISO_8859_1)
        } else runCatching { charset("windows-1252") }.getOrDefault(Charsets.ISO_8859_1)
        val map = HashMap<Int, String>()
        for (code in 32..255) map[code] = String(byteArrayOf(code.toByte()), charset)
        var code = 0
        (pdf.resolve(pdf.dict(encoding)?.get("Differences")) as? List<*>)?.forEach {
            if (it is Number) code = it.toInt()
            else if (it is Name) {
                val n = it.value
                val named = when {
                    n.length == 1 -> n
                    n.startsWith("uni") && n.length == 7 -> n.substring(3).toIntOrNull(16)?.toChar()?.toString()
                    n == "space" -> " "
                    else -> null
                }
                if (named != null) map[code] = named else map.remove(code)
                code++
            }
        }
        return map
    }

    private companion object {
        const val MAX_GLYPHS = 100_000
    }
}

/** Reads the bfchar and bfrange parts of a ToUnicode map. */
internal fun unicodeMap(data: ByteArray): Map<Int, String> {
    val map = HashMap<Int, String>()
    val parser = Parser(data)
    fun code(s: Str) = s.bytes.fold(0) { v, b -> v shl 8 or (b.toInt() and 0xFF) }
    fun text(s: Str) = String(s.bytes, Charsets.UTF_16BE)
    var mode = ""
    val values = ArrayList<Any?>()
    while (!parser.finished() && map.size < 100_000) {
        val c = parser.next()
        if (c == '<'.code || c == '['.code) {
            val value = runCatching { parser.value() }.getOrNull() ?: break
            if (mode.isEmpty()) continue
            values += value
            if (mode == "char" && values.size == 2) {
                val (from, to) = values
                if (from is Str && to is Str) map[code(from)] = text(to)
                values.clear()
            } else if (mode == "range" && values.size == 3) {
                val (from, to, start) = values
                if (from is Str && to is Str) {
                    val first = code(from)
                    for (k in 0..minOf(code(to) - first, 0xFFFF)) {
                        if (start is Str) {
                            val s = text(start)
                            if (s.isNotEmpty()) map[first + k] = s.dropLast(1) + (s.last() + k)
                        } else if (start is List<*>) (start.getOrNull(k) as? Str)?.let { map[first + k] = text(it) }
                    }
                }
                values.clear()
            }
        } else {
            val word = parser.word()
            if (word.isEmpty()) parser.at++
            when (word) {
                "beginbfchar" -> mode = "char"
                "beginbfrange" -> mode = "range"
                "endbfchar", "endbfrange" -> mode = ""
            }
            values.clear()
        }
    }
    return map
}

/**
 * The text that annotations of page [index] carry with them, such as typed boxes,
 * with where each is. Exact, whatever the fonts drawing it can tell.
 */
fun PdfFile.notes(index: Int): List<TextLine> {
    val page = page(index)
    val box = numbers(page["CropBox"] ?: page["MediaBox"])?.takeIf { it.size == 4 } ?: return emptyList()
    if ((resolve(page["Rotate"]) as? Number)?.toInt()?.let { it % 360 != 0 } == true) return emptyList()
    return (resolve(page["Annots"]) as? List<*>).orEmpty().mapNotNull { entry ->
        val d = dict(entry) ?: return@mapNotNull null
        if (d["Subtype"] != Name("FreeText")) return@mapNotNull null
        val words = (resolve(d["Contents"]) as? Str)?.text() ?: return@mapNotNull null
        val rect = numbers(d["Rect"])?.takeIf { it.size == 4 } ?: return@mapNotNull null
        val left = (minOf(rect[0], rect[2]) - minOf(box[0], box[2])).toFloat()
        val right = (maxOf(rect[0], rect[2]) - minOf(box[0], box[2])).toFloat()
        val top = (maxOf(box[1], box[3]) - maxOf(rect[1], rect[3])).toFloat()
        val bottom = (maxOf(box[1], box[3]) - minOf(rect[1], rect[3])).toFloat()
        TextLine(words, FloatArray(words.length) { left }, FloatArray(words.length) { right }, top, bottom)
    }
}

/** The lines of page [index], top to bottom. Empty for a page that is only pictures. */
fun PdfFile.text(index: Int): List<TextLine> {
    val page = page(index)
    fun box(key: String) = numbers(page[key])?.takeIf { it.size == 4 }?.let {
        doubleArrayOf(minOf(it[0], it[2]), minOf(it[1], it[3]), maxOf(it[0], it[2]), maxOf(it[1], it[3]))
    }
    val media = box("MediaBox") ?: doubleArrayOf(0.0, 0.0, 612.0, 792.0)
    val crop = box("CropBox")?.let {
        doubleArrayOf(maxOf(it[0], media[0]), maxOf(it[1], media[1]), minOf(it[2], media[2]), minOf(it[3], media[3]))
    } ?: media
    val (x0, y0, x1, y1) = crop.toList()
    val display = when (Math.floorMod((resolve(page["Rotate"]) as? Number)?.toInt() ?: 0, 360)) {
        90 -> Matrix(0.0, 1.0, 1.0, 0.0, -y0, -x0)
        180 -> Matrix(-1.0, 0.0, 0.0, 1.0, x1, -y0)
        270 -> Matrix(0.0, -1.0, -1.0, 0.0, y1, x1)
        else -> Matrix(1.0, 0.0, 0.0, -1.0, -x0, y1)
    }
    val reader = Reader(this, display)
    val contents = resolve(page["Contents"])
    val parts = (if (contents is List<*>) contents.map { resolve(it) } else listOf(contents)).filterIsInstance<Stream>()
    val joined = java.io.ByteArrayOutputStream()
    parts.forEach {
        joined.write(decode(it))
        joined.write('\n'.code)
    }
    try {
        reader.run(joined.toByteArray(), dict(page["Resources"]) ?: emptyMap(), Matrix.IDENTITY, 0)
    } catch (e: IOException) {
        // What was read before the fault is still worth having.
    }
    return lines(reader.glyphs).onEach { it.exact = !reader.guessed }
}

private fun isMark(c: Char): Boolean {
    val type = Character.getType(c)
    // The second range holds vowel marks as presentation forms, drawn on their own.
    return type == Character.NON_SPACING_MARK.toInt() || c in 'ﱞ'..'ﱣ' || c == 'ـ' ||
        (c in 'ﹰ'..'ﹿ')
}

private fun isRtl(c: Char) = c in '֐'..'ࣿ' && c !in '٠'..'٩' && c !in '۰'..'۹' ||
    c in 'יִ'..'﷿' || c in 'ﹰ'..'\uFEFF'

private fun isLtr(c: Char) = c.isLetterOrDigit() && !isRtl(c)

private fun lines(all: List<Glyph>): List<TextLine> {
    // Marks sit above and below the line and are not searched for, so they go first.
    val glyphs = all.mapNotNull { g ->
        val letters = g.text.filterNot { isMark(it) || it == '\u0000' }
        if (letters.isEmpty()) null else Glyph(letters, g.left, g.right, g.base, g.size)
    }.sortedBy { it.base }
    val rows = ArrayList<ArrayList<Glyph>>()
    var base = 0f
    for (g in glyphs) {
        val row = rows.lastOrNull()
        if (row != null && g.base - base <= 0.45f * g.size) row += g
        else {
            rows += arrayListOf(g)
            base = g.base
        }
    }
    return rows.map { row -> line(row.sortedBy { it.left + it.right }) }
}

/** Turns a row of letters, given left to right, into the order they are read. */
private fun line(row: List<Glyph>): TextLine {
    // Spaces are put back where the gaps are, whether or not the file drew any.
    val cells = ArrayList<Glyph>()
    var edge = -Float.MAX_VALUE
    var gap = false
    for (g in row) {
        if (g.text.isBlank()) {
            gap = true
            continue
        }
        if (cells.isNotEmpty() && (gap || g.left - edge > 0.18f * g.size)) {
            cells += Glyph(" ", minOf(edge, g.left), maxOf(edge, g.left), g.base, g.size)
        }
        cells += g
        edge = maxOf(edge, g.right)
        gap = false
    }
    val rtlCount = cells.count { c -> c.text.any(::isRtl) }
    val rtl = rtlCount > cells.count { c -> c.text.any(::isLtr) }
    // Runs against the line's direction are turned round again within it.
    val ordered = ArrayList(if (rtl) cells.asReversed() else cells)
    fun against(g: Glyph) = g.text.any { if (rtl) isLtr(it) else isRtl(it) }
    fun along(g: Glyph) = g.text.any { if (rtl) isRtl(it) else isLtr(it) }
    var i = 0
    while (i < ordered.size) {
        if (!against(ordered[i])) {
            i++
            continue
        }
        var end = i
        var j = i + 1
        while (j < ordered.size && !along(ordered[j])) {
            if (against(ordered[j])) end = j
            j++
        }
        ordered.subList(i, end + 1).reverse()
        i = end + 1
    }
    val text = StringBuilder()
    val left = ArrayList<Float>()
    val right = ArrayList<Float>()
    for (g in ordered) {
        // A joined form stands for several letters: they share its width.
        val share = (g.right - g.left) / g.text.length
        g.text.forEachIndexed { k, c ->
            text.append(c)
            val at = if (g.text.any(::isRtl)) g.right - (k + 1) * share else g.left + k * share
            left += at
            right += at + share
        }
    }
    val size = cells.maxOfOrNull { it.size } ?: 0f
    val baseline = if (cells.isEmpty()) 0f else cells.map { it.base }.sorted()[cells.size / 2]
    return TextLine(text.toString(), left.toFloatArray(), right.toFloatArray(), baseline - 0.9f * size, baseline + 0.3f * size)
}
