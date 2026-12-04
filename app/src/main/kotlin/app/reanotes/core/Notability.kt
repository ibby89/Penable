/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package app.reanotes.core

import java.io.IOException
import java.text.Normalizer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt

/*
 * Reads a Notability note. The format is not published: this follows what versions
 * 8.4 and 11.0 write. Notability's canvas is one long strip in its own units, cut
 * here into pages shaped as its own PDF export cuts them.
 */

private const val WIDTH = 612f
private const val HEIGHT = 803.25f

/** Notability's left margin outside its coordinates, in points, measured from its exports. */
private const val LEFT = 15f

/** Space inside a text box, in Notability units, and between lines relative to size. */
private const val INSET = 8f
private const val LINE_HEIGHT = 1.366f

/** An average letter's width relative to its size, for guessing where Notability wrapped. */
private const val LETTER = 0.5f

/**
 * Our brushes at Notability's widths: the pen lays down about a quarter more ink,
 * measured against its export, and the highlighter's slanted tip leaves gaps.
 */
private const val PEN_WIDTH = 1f
/** Notes laid out this wide draw their pens lighter. */
private const val WIDE_NOTE = 700f
private const val WIDE_PEN_WIDTH = 0.8f
/** Shapes in this style come out about half as heavy. */
private const val FINE_STYLE = 5
private const val FINE_WIDTH = 0.5f
private const val HIGHLIGHT_WIDTH = 1.15f

private const val STEP = 1.5f // points between samples along a curve
private const val SHAPE_STEP = 4f
private const val CURVE_STEPS = 24
private val SHAPES = setOf("line", "circle", "ellipse", "rectangle", "square", "triangle", "polygon")
private const val MAX_PAGES = 2000
private const val MAX_POINTS = 4_000_000

/** What could not be brought across as it was. */
enum class Lost { FONTS, PAGE_TEXT, AUDIO, PDF, PDF_MARKS, SHAPES, PICTURE_DRAWING, PICTURE, PAPER, LIST_MARKERS, CAPTION }

/**
 * One page. With a PDF behind it, [pdf] names the file inside the note and [index]
 * its page, and the page and everything on it are in that PDF page's own points.
 */
class NotePage(
    val strokes: List<StrokeData>,
    val texts: List<TextBox>,
    val pdf: String? = null,
    val index: Int = 0,
    val width: Float = 612f,
    val height: Float = 803.25f,
    val bookmarked: Boolean = false,
)

/** A box's picture is named by its path inside the note until it is stored. */
class Note(
    val paper: Paper,
    val pages: List<NotePage>,
    val strokes: Int,
    val shapes: Int,
    val pictures: Int,
    val boxes: Int,
    val lost: Set<Lost>,
)

private class Placed<T>(val page: Int, val item: T)

/** What lies behind a page, and its height when 612 points wide. */
private class Sheet(
    val height: Float, val pdf: String? = null, val index: Int = 0,
    val size: Pair<Float, Float>? = null, val bookmarked: Boolean = false,
    /** The PDF sits unstretched in the middle of a page 612 points wide. */
    val centred: Boolean = false,
)

/**
 * [pixels] gives a picture's width and height inside the note, and [pdfPages] the
 * page sizes of a PDF inside it; each null if it is missing or unreadable.
 */
fun readNotability(
    session: ByteArray,
    pdfPages: (String) -> List<Pair<Float, Float>>? = { null },
    pixels: (String) -> Pair<Int, Int>?,
): Note = try {
    Reader(Archive(session).root, pixels, pdfPages).read()
} catch (e: RuntimeException) {
    // A field of another kind than expected.
    throw IOException("not a note this can read", e)
}

private fun Any?.map() = this as? Map<*, *>
private fun Any?.list() = this as? List<*> ?: emptyList<Any?>()
private fun Any?.number() = (this as? Number)?.toFloat()

/** Numbers out of "{x, y}" and the like. */
private fun numbers(value: Any?) = (value as? String)?.split(',')
    ?.mapNotNull { it.trim('{', '}', ' ').toFloatOrNull() } ?: emptyList()

private class Reader(
    private val root: Map<*, *>,
    private val pixels: (String) -> Pair<Int, Int>?,
    private val pdfPages: (String) -> List<Pair<Float, Float>>?,
) {
    private val rich = root["richText"].map() ?: throw IOException("no contents")
    private val width = rich["reflowState"].map()?.get("pageWidthInDocumentCoordsKey").number()
        ?.takeIf { it in 100f..5000f } ?: throw IOException("no page width")
    private val scale = WIDTH / width
    private val penWidth = if (width < WIDE_NOTE) PEN_WIDTH else WIDE_PEN_WIDTH
    private val lost = mutableSetOf<Lost>()
    private val strokes = mutableListOf<Placed<StrokeData>>()
    private val texts = mutableListOf<Placed<TextBox>>()
    private var id = 1L
    private var shapes = 0
    private var curves = 0
    private var pictures = 0
    private var boxes = 0
    private var points = 0

    private val sheets = mutableListOf<Sheet>()
    private val tops = mutableListOf<Float>()
    /** The page repeated behind every page, when the paper itself is a PDF. */
    private var template: Sheet? = null

    private fun sheet(name: String, index: Int, bookmarked: Boolean): Sheet? {
        val path = "PDFs/$name"
        val size = pdfPages(path)?.getOrNull(index)?.takeIf { it.first > 0 && it.second > 0 }
        if (size == null) {
            lost += Lost.PDF
            return null
        }
        // Notes from before paper settings centre a narrower PDF instead of widening it.
        val centred = root["NBNoteTakingSessionDocumentPaperLayoutModelKey"] == null && size.first < WIDTH
        val height = if (centred) size.second else WIDTH * size.second / size.first
        return Sheet(height, path, index, size, bookmarked, centred)
    }

    /** Which PDF page, if any, lies behind each page of the note. */
    private fun plan() {
        val files = rich["pdfFiles"].list().mapNotNull { it.map() }
        if (files.any { it["highlights"].list().isNotEmpty() }) lost += Lost.PDF_MARKS
        val names = files.mapNotNull { it["pdfFileName"] as? String }
        val layout = rich["pageLayoutArray"].list().map { it.map() }
        if (layout.size > MAX_PAGES) throw IOException("too many pages")
        for (entry in layout) {
            val bookmarked = entry?.get("kPageLayoutPageIsBookmarkedKey") == true
            // A very large number marks a page with no PDF.
            val number = (entry?.get("kPageLayoutPDFPageNumberKey") as? Number)?.toLong()?.takeIf { it in 1..100_000 }
            val name = entry?.get("kPageLayoutPDFFileNameKey") as? String
                ?: entry?.get("kPageLayoutPDFFileKey").map()?.get("pdfFileName") as? String
                ?: names.singleOrNull()
            val found = if (number != null && name != null) sheet(name, number.toInt() - 1, bookmarked) else null
            add(found ?: Sheet(blankHeight(), bookmarked = bookmarked))
        }
        if (layout.isEmpty() && names.isNotEmpty()) template = sheet(names[0], 0, false)
        if (sheets.isEmpty()) add(template ?: Sheet(HEIGHT))
    }

    private fun add(sheet: Sheet) {
        tops.add(if (tops.isEmpty()) 0f else tops.last() + sheets.last().height)
        sheets.add(sheet)
    }

    private fun grow() = add(template ?: Sheet(blankHeight()))

    /** A page with no PDF takes the shape of the one before, unless that was a wide slide. */
    private fun blankHeight() = sheets.lastOrNull()?.height?.takeIf { it > WIDTH } ?: HEIGHT

    fun read(): Note {
        plan()
        val placed = rich["mediaObjects"].list().mapNotNull { it.map() }
        // Lower things first, so that they are drawn first.
        placed.sortedBy { it["zIndex"].number() ?: 0f }.forEach(::media)
        pageText(placed)
        rich["Handwriting Overlay"].map()?.get("SpatialHash").map()?.let(::ink)
        // Pages listed without a PDF and without contents are only room Notability keeps at the end.
        val written = (strokes.map { it.page } + texts.map { it.page }).maxOrNull() ?: 0
        val last = maxOf(written, sheets.indexOfLast { it.pdf != null })
        while (sheets.size <= last) grow()
        val onPage = strokes.groupBy { it.page }
        val textOnPage = texts.groupBy { it.page }
        val pages = (0..last).map { p ->
            val sheet = sheets[p]
            // Everything was laid out 612 points wide; a PDF page keeps its own size.
            val width = sheet.size?.first ?: WIDTH
            val k = if (sheet.centred) 1f else width / WIDTH
            val dx = if (sheet.centred) (width - WIDTH) / 2 else 0f
            val same = k == 1f && dx == 0f
            NotePage(
                onPage[p].orEmpty().map { if (same) it.item else it.item.moved(k, dx) },
                textOnPage[p].orEmpty().map {
                    if (same) it.item else it.item.transformed(Affine(k, 0f, 0f, k, dx, 0f), it.item.id)
                },
                sheet.pdf, sheet.index, sheet.size?.first ?: WIDTH, sheet.size?.second ?: HEIGHT, sheet.bookmarked,
            )
        }
        return Note(paper(), pages, curves, shapes, pictures, boxes, lost)
    }

    private fun paper(): Paper {
        val style = root["NBNoteTakingSessionDocumentPaperLayoutModelKey"].map()
            ?.get("documentPaperAttributes").map()?.get("lineStyle2") as? String
        // Older notes give only a number.
        val number = root["paperLineStyle"].number()?.toInt() ?: 0
        return when {
            style?.startsWith("Grid") == true -> Paper.NOTABILITY_GRID
            style?.startsWith("Dot") == true -> Paper.DOTS
            style?.startsWith("Lines:false:false") == true -> Paper.NOTABILITY_WIDE
            style?.startsWith("Line") == true || style?.startsWith("Ruled") == true -> Paper.NOTABILITY_RULED
            style == null && number == 2 -> Paper.NOTABILITY_RULED
            style == null && number == 6 -> Paper.NOTABILITY_GRID
            else -> {
                if (style == null && number != 0) lost += Lost.PAPER
                Paper.PLAIN
            }
        }
    }

    private fun StrokeData.moved(k: Float, dx: Float) = StrokeData(
        id, tool, color, size * k,
        FloatArray(samples.size) {
            when (it % STRIDE) {
                0 -> samples[it] * k + dx
                1 -> samples[it] * k
                else -> samples[it]
            }
        },
        order,
    )

    /** The page for a height in points down the whole note, and the height on that page. */
    private fun place(y: Float): Pair<Int, Float> {
        if (!y.isFinite()) throw IOException("bad position")
        while (y >= tops.last() + sheets.last().height && sheets.size < MAX_PAGES) grow()
        var page = tops.binarySearch(y)
        if (page < 0) page = (-page - 2).coerceAtLeast(0)
        return page to y - tops[page]
    }

    // Handwriting and shapes.

    private fun buffer(value: Any?) =
        ByteBuffer.wrap(value as? ByteArray ?: ByteArray(0)).order(ByteOrder.LITTLE_ENDIAN)

    private fun ink(hash: Map<*, *>) {
        val counts = buffer(hash["curvesnumpoints"]).asIntBuffer()
        val xy = buffer(hash["curvespoints"]).asFloatBuffer()
        val forces = buffer(hash["curvesfractionalwidths"]).asFloatBuffer()
        val widths = buffer(hash["curveswidth"]).asFloatBuffer()
        val colours = buffer(hash["curvescolors"])
        val drawn = ArrayList<() -> Unit>()
        var point = 0
        var force = 0
        for (c in 0 until counts.limit()) {
            val n = counts[c]
            if (n < 1 || n % 3 != 1 || (point + n) * 2 > xy.limit() || c >= widths.limit()) throw IOException("bad ink")
            val first = point
            val firstForce = force
            point += n
            force += (n - 1) / 3 + 1
            val r = colours.get(c * 4).toInt() and 0xFF
            val g = colours.get(c * 4 + 1).toInt() and 0xFF
            val b = colours.get(c * 4 + 2).toInt() and 0xFF
            val a = colours.get(c * 4 + 3).toInt() and 0xFF
            drawn += {
                curve(
                    FloatArray(n * 2) { xy[first * 2 + it] },
                    { i -> if (firstForce + i < forces.limit()) forces[firstForce + i] else 1f },
                    widths[c], (a shl 24) or (r shl 16) or (g shl 8) or b,
                )
            }
        }
        // Shapes name their places in the drawing order; curves fill the rest.
        val shaped = (hash["shapes"] as? ByteArray)?.takeIf { it.isNotEmpty() }?.let { readPlist(it).map() }
        val kinds = shaped?.get("kinds").list()
        val figures = shaped?.get("shapes").list()
        val places = shaped?.get("indices").list()
        val at = HashMap<Int, () -> Unit>()
        val rest = ArrayList<() -> Unit>()
        figures.forEachIndexed { i, figure ->
            val kind = kinds.getOrNull(i) as? String
            if (kind !in SHAPES) {
                lost += Lost.SHAPES
                return@forEachIndexed
            }
            val draw = { shape(kind!!, figure.map() ?: emptyMap<Any, Any>()) }
            val place = places.getOrNull(i).number()?.toInt()
            if (place == null || at.putIfAbsent(place, draw) != null) rest += draw
        }
        var next = 0
        var slot = 0
        while (next < drawn.size || at.isNotEmpty()) {
            val shape = at.remove(slot++)
            if (shape != null) shape() else if (next < drawn.size) drawn[next++]() else {
                at.toSortedMap().values.forEach { it() }
                at.clear()
            }
        }
        rest.forEach { it() }
    }

    private fun add(tool: Tool, color: Int, size: Float, samples: FloatArray) {
        var top = Float.MAX_VALUE
        var bottom = -Float.MAX_VALUE
        for (i in samples.indices step STRIDE) {
            if (!samples[i].isFinite() || !samples[i + 1].isFinite()) throw IOException("bad point")
            top = minOf(top, samples[i + 1])
            bottom = maxOf(bottom, samples[i + 1])
        }
        // A line that crosses a page edge stays whole, on the page holding its middle.
        val page = place((top + bottom) / 2).first
        for (i in samples.indices step STRIDE) samples[i + 1] -= tops[page]
        strokes += Placed(page, StrokeData(id++, tool, color, size, samples))
    }

    private fun curve(p: FloatArray, force: (Int) -> Float, width: Float, color: Int) {
        val out = ArrayList<Float>()
        var time = 0f
        val highlight = color ushr 24 != 0xFF
        fun sample(x: Float, y: Float, f: Float) {
            if (++points > MAX_POINTS) throw IOException("too much ink")
            out.add(x * scale + LEFT)
            out.add(y * scale)
            out.add(time)
            out.add(if (highlight) 0.5f else (f * 0.5f).coerceIn(0.05f, 1f))
            out.add(-1f)
            out.add(-1f)
            time += 8f
        }
        sample(p[0], p[1], force(0))
        for (s in 0 until (p.size / 2 - 1) / 3) {
            val o = s * 6
            var length = 0f
            for (k in 0 until 3) length += hypot(p[o + k * 2 + 2] - p[o + k * 2], p[o + k * 2 + 3] - p[o + k * 2 + 1])
            val steps = ceil(length * scale / STEP).toInt().coerceIn(1, 64)
            for (i in 1..steps) {
                val t = i.toFloat() / steps
                val u = 1 - t
                fun bezier(c: Int) = u * u * u * p[o + c] + 3 * u * u * t * p[o + 2 + c] +
                    3 * u * t * t * p[o + 4 + c] + t * t * t * p[o + 6 + c]
                sample(bezier(0), bezier(1), force(s) + (force(s + 1) - force(s)) * t)
            }
        }
        val size = width * scale * if (highlight) HIGHLIGHT_WIDTH else penWidth
        add(if (highlight) Tool.HIGHLIGHTER else Tool.PEN, color, size, out.toFloatArray())
        curves++
    }

    private fun point(value: Any?) = value.list().mapNotNull { it.number() }.takeIf { it.size == 2 }

    private fun colour(value: Any?): Int? {
        val rgba = value.map()?.get("rgba").list().mapNotNull { it.number() }
            .map { (it * 255).roundToInt().coerceIn(0, 255) }
        return if (rgba.size == 4) (rgba[3] shl 24) or (rgba[0] shl 16) or (rgba[1] shl 8) or rgba[2] else null
    }

    /** The shape's outline as x,y pairs in Notability units. */
    private fun outline(kind: String, figure: Map<*, *>): FloatArray? {
        if (kind == "line") {
            val a = point(figure["startPt"]) ?: return null
            val b = point(figure["endPt"]) ?: return null
            val c = point(figure["controlPoint1"]) ?: return floatArrayOf(a[0], a[1], b[0], b[1])
            // A bent line is a curve with one control point.
            return FloatArray(CURVE_STEPS * 2 + 2) {
                val t = (it / 2).toFloat() / CURVE_STEPS
                val u = 1 - t
                u * u * a[it % 2] + 2 * u * t * c[it % 2] + t * t * b[it % 2]
            }
        }
        if (kind == "circle" || kind == "ellipse") {
            val corners = figure["rotatedRect"].map()?.get("corners").list().mapNotNull { point(it) }
            if (corners.size != 4) return null
            val cx = corners.sumOf { it[0].toDouble() }.toFloat() / 4
            val cy = corners.sumOf { it[1].toDouble() }.toFloat() / 4
            val across = hypot(corners[1][0] - corners[0][0], corners[1][1] - corners[0][1]) / 2
            val down = hypot(corners[2][0] - corners[1][0], corners[2][1] - corners[1][1]) / 2
            val angle = atan2(corners[1][1] - corners[0][1], corners[1][0] - corners[0][0])
            return ellipse(cx - across, cy - down, cx + across, cy + down, angle).line
        }
        val points = figure["points"].list().mapNotNull { point(it) }
        if (points.size < 2) return null
        val all = if (figure["isClosed"] == true) points + listOf(points[0]) else points
        return FloatArray(all.size * 2) { all[it / 2][it % 2] }
    }

    private fun shape(kind: String, figure: Map<*, *>) {
        val look = figure["appearance"].map()
        val line = outline(kind, figure)
        val color = colour(look?.get("strokeColor"))
        if (line == null || color == null) {
            lost += Lost.SHAPES
            return
        }
        for (i in line.indices) line[i] = line[i] * scale + if (i % 2 == 0) LEFT else 0f
        var length = 0f
        for (i in 2 until line.size step 2) length += hypot(line[i] - line[i - 2], line[i + 1] - line[i - 1])
        if (!length.isFinite() || length > 100_000) throw IOException("bad shape")
        fun samples(of: FloatArray) = FloatArray(of.size / 2 * STRIDE) {
            when (it % STRIDE) {
                0 -> of[it / STRIDE * 2]
                1 -> of[it / STRIDE * 2 + 1]
                else -> 0f
            }
        }
        val fine = look?.get("style").number()?.toInt() == FINE_STYLE
        val width = (look?.get("strokeWidth").number() ?: 1f) * scale * if (fine) FINE_WIDTH else 1f
        colour(look?.get("fillColor"))?.takeIf { it ushr 24 != 0 }?.let {
            add(Tool.SHAPE_FILL, it, width, samples(line))
        }
        add(Tool.SHAPE, color, width, samples(subdivided(line, SHAPE_STEP)))
        shapes++
    }

    // Text and pictures.

    private class Run(
        val start: Int, val end: Int, val size: Float, val color: Int,
        val bold: Boolean, val italic: Boolean, val underline: Boolean, val indent: Int, val list: Int,
    )

    private fun runs(string: Map<*, *>, length: Int): List<Run> = string["subRangesKey"].list().mapNotNull { it.map() }
        .mapNotNull { range ->
            val (start, count) = numbers(range["subRangeRangeKey"]).map { it.toInt() }.takeIf { it.size == 2 }
                ?: return@mapNotNull null
            val font = range["subRangeFontKey"].map()
            val name = font?.get("NSFontNameAttribute") as? String ?: ""
            val other = range["subRangeOtherAttributesKey"].map()
            val rgba = numbers(range["subRangeColorCrossPlatformKey"]).map { (it * 255).roundToInt().coerceIn(0, 255) }
            if (name.isNotEmpty()) lost += Lost.FONTS
            Run(
                start.coerceIn(0, length), (start + count).coerceIn(0, length),
                font?.get("NSFontSizeAttribute").number()?.coerceIn(4f, 400f) ?: 14f,
                if (rgba.size == 4) (rgba[3] shl 24) or (rgba[0] shl 16) or (rgba[1] shl 8) or rgba[2] else 0xFF000000.toInt(),
                listOf("Bold", "Heavy", "Black").any { it in name },
                "Italic" in name || "Oblique" in name,
                (other?.get("NSUnderline").number() ?: 0f) != 0f,
                other?.get("indent-level").number()?.toInt() ?: 0,
                other?.get("indent-decoration-style").number()?.toInt() ?: 0,
            )
        }.sortedBy { it.start }

    /** The box for characters [from] until [to] of an attributed string. Sizes stay in Notability units until here. */
    private fun box(text: String, runs: List<Run>, from: Int, to: Int, x: Float, y: Float, width: Float): TextBox {
        val inside = runs.filter { it.end > from && it.start < to }
        fun length(r: Run) = minOf(r.end, to) - maxOf(r.start, from)
        fun <T> usual(of: (Run) -> T, otherwise: T) = inside.groupBy(of)
            .maxByOrNull { group -> group.value.sumOf { length(it) } }?.key ?: otherwise
        val size = usual({ it.size }, 14f)
        val color = usual({ it.color }, 0xFF000000.toInt())
        val spans = mutableListOf<Span>()
        for (r in inside) {
            val a = maxOf(r.start, from) - from
            val b = minOf(r.end, to) - from
            if (r.size != size) spans += Span(a, b, Mark.SIZE, (r.size * scale * SIZE_STEPS).roundToInt())
            if (r.color != color) spans += Span(a, b, Mark.COLOR, r.color)
            if (r.bold) spans += Span(a, b, Mark.BOLD)
            if (r.italic) spans += Span(a, b, Mark.ITALIC)
            if (r.underline) spans += Span(a, b, Mark.UNDERLINE)
        }
        val words = text.substring(from, to)
        var at = from
        val indents = words.split('\n').map { paragraph ->
            val run = runs.firstOrNull { at >= it.start && at < it.end }
            at += paragraph.length + 1
            if (run == null || paragraph.isBlank()) 0 else {
                // Style 1 only sets a paragraph in; others draw markers that are not known here.
                if (run.list > 1) lost += Lost.LIST_MARKERS
                (run.indent + if (run.list != 0) 1 else 0).coerceIn(0, MAX_INDENT)
            }
        }.dropLastWhile { it == 0 }
        boxes++
        return TextBox(
            id++, id, x, y, width, words, merged(spans), size = size * scale, color = color, indents = indents,
        )
    }

    /** A stretch of words without a large gap: characters [from] until [to], [top] below the start. */
    private class Block(val from: Int, val to: Int, val top: Float, val height: Float)

    /**
     * Splits at two or more blank lines, which is where Notability leaves room for
     * something else. Heights are estimated as it would lay the text out, [across]
     * units wide, so that each part starts where it did.
     */
    private fun blocks(text: String, runs: List<Run>, across: Float): List<Block> {
        val out = mutableListOf<Block>()
        var y = 0f
        var at = 0
        var from = -1
        var to = 0
        var top = 0f
        var bottom = 0f
        var blank = 0
        fun flush() {
            if (from >= 0) out += Block(from, to, top, bottom - top)
            from = -1
        }
        for (line in text.split('\n')) {
            val size = runs.firstOrNull { at >= it.start && at < it.end }?.size ?: 14f
            val lines = ceil(line.trimEnd().length * size * LETTER / maxOf(across, size)).coerceAtLeast(1f)
            val height = lines * size * LINE_HEIGHT
            if (line.isBlank()) {
                if (++blank > 1) flush()
            } else {
                if (from < 0) {
                    from = at
                    top = y
                }
                to = at + line.trimEnd().length
                bottom = y + height
                blank = 0
            }
            y += height
            at += line.length + 1
        }
        flush()
        return out
    }

    private fun media(m: Map<*, *>) {
        val origin = numbers(m["documentContentOrigin"])
        val extent = numbers(m["unscaledContentSize"])
        if (origin.size != 2 || extent.size != 2) return
        val caption = m["captionFieldText"] as? String
        if (!caption.isNullOrEmpty() && caption != "\$null") lost += Lost.CAPTION
        val store = m["textStore"].map()
        if (store != null) {
            if ((store["Handwriting Overlay"].map()?.get("SpatialHash").map()?.get("numcurves").number() ?: 0f) > 0) {
                lost += Lost.PICTURE_DRAWING
            }
            val string = store["attributedString"].map() ?: return
            val text = string["stringKey"] as? String ?: return
            if (text.isBlank()) return
            val runs = runs(string, text.length)
            val across = extent[0] - 2 * INSET
            for (block in blocks(text, runs, across)) {
                val (page, y) = place((origin[1] + INSET + block.top) * scale - PAD)
                texts += Placed(
                    page,
                    box(
                        text, runs, block.from, block.to, (origin[0] + INSET) * scale + LEFT - PAD_SIDE, y,
                        maxOf(24f, across * scale + 2 * PAD_SIDE),
                    ),
                )
            }
            return
        }
        picture(m, origin, extent)
    }

    /** Typed straight onto the page. */
    private fun pageText(around: List<Map<*, *>>) {
        val string = rich["attributedString"].map() ?: return
        val text = string["stringKey"] as? String ?: return
        if (text.isBlank()) return
        lost += Lost.PAGE_TEXT
        val runs = runs(string, text.length)
        // Notability flows these words around what is placed on the page. Only roughly
        // followed: a block starting inside something on the left half moves below it.
        val obstacles = around.mapNotNull { m ->
            val origin = numbers(m["documentContentOrigin"])
            val extent = numbers(m["unscaledContentSize"])
            if (origin.size != 2 || extent.size != 2 || origin[0] > width * 0.45f) null
            else origin[1] to origin[1] + extent[1]
        }.sortedBy { it.first }
        var shift = 0f
        for (block in blocks(text, runs, width - 2 * LEFT / scale)) {
            for ((from, to) in obstacles) {
                if (block.top + shift + block.height > from && block.top + shift < to) shift = to - block.top
            }
            val (page, down) = place((block.top + shift) * scale - PAD)
            texts += Placed(page, box(text, runs, block.from, block.to, LEFT - PAD_SIDE, down, WIDTH - 2 * LEFT))
        }
    }

    private fun picture(m: Map<*, *>, origin: List<Float>, extent: List<Float>) {
        val figure = m["figure"].map()
        if (figure?.get("kFigurePrimitiveObjectsArrayKey").list().isNotEmpty()) lost += Lost.PICTURE_DRAWING
        val original = figure?.get("FigureBackgroundObjectKey").map()?.get("kImageObjectSnapshotKey").map()
            ?.get("relativePath") as? String
        val snapshot = m["contentSnapshot"].map()?.get("relativePath") as? String
        var path = original
        var size = original?.let(pixels)
        if (size == null) {
            path = snapshot
            size = snapshot?.let(pixels)
        }
        if (path == null || size == null || size.first <= 0 || size.second <= 0 || extent[0] <= 0) {
            lost += Lost.PICTURE
            return
        }
        // The crop is in the original's pixels; the snapshot already has it applied.
        val crop = numbers(figure?.get("FigureCropRectKey")).takeIf { path == original && it.size == 4 }
        var picture = Picture(path, size.second.toFloat() / size.first)
        if (crop != null) {
            val left = (crop[0] / size.first).coerceIn(0f, 1f)
            val top = (crop[1] / size.second).coerceIn(0f, 1f)
            val right = ((crop[0] + crop[2]) / size.first).coerceIn(0f, 1f)
            val bottom = ((crop[1] + crop[3]) / size.second).coerceIn(0f, 1f)
            if (right > left && bottom > top) picture = picture.copy(left = left, top = top, right = right, bottom = bottom)
        }
        val (page, y) = place(origin[1] * scale)
        val angle = Math.toRadians((m["rotationDegrees"].number() ?: 0f).toDouble()).toFloat()
        texts += Placed(
            page,
            TextBox(id++, id, origin[0] * scale + LEFT, y, extent[0] * scale, "", picture = picture, angle = angle),
        )
        pictures++
    }

    private companion object {
        /** The space a ReaNotes box keeps around its words, in points. */
        const val PAD = 4f
        const val PAD_SIDE = 6f
    }
}

private const val MAX_DEPTH = 16
private const val MAX_IN_ARCHIVE = 5000

/** A note inside a zip: the folders above it, its name, and the zip entry. */
class Archived(val folders: List<String>, val name: String, val entry: String)

/**
 * The notes among a zip's entry names, with their folders. The parts are only ever
 * used as names in the library, never as file paths.
 */
fun notesIn(entries: Sequence<String>): List<Archived> = entries.mapNotNull { entry ->
    if (!entry.endsWith(".note", ignoreCase = true)) return@mapNotNull null
    // macOS stores names decomposed, and adds hidden copies of files beside them.
    val parts = Normalizer.normalize(entry, Normalizer.Form.NFC).split('/', '\\').filter { it.isNotBlank() }
    if (parts.size > MAX_DEPTH || parts.any { it.startsWith(".") || it == "__MACOSX" }) return@mapNotNull null
    val name = parts.last().dropLast(".note".length).take(200).ifBlank { return@mapNotNull null }
    Archived(parts.dropLast(1).map { it.take(200) }, name, entry)
}.take(MAX_IN_ARCHIVE).toList()
